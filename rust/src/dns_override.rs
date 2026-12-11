//! **DNS override**: resolvers on the mesh, picked by npub, that take every
//! non-`.fips` query the VPN relays.
//!
//! With the VPN up, the tunnel advertises only the `fd00::53` sentinel, and
//! the bridge relays every non-`.fips` query to the underlying network's
//! resolvers (`fips_host::tun`'s DNS module). A user who runs their own
//! resolver on a FIPS node (a Pi-hole at home, say) has no way to send their
//! queries there instead: the phone runs one VPN, and this one is it.
//!
//! This is that way, through the bridge's own [`Hooks::relay_dns`]:
//!
//! - **No servers** (the default): `None`, so the bridge asks the network's
//!   resolvers exactly as before.
//! - **Servers set**: the query goes over the mesh, from this node's own
//!   address, to `[server]:53` of every server at once; the first answer
//!   wins. A failure (SERVFAIL, NXDOMAIN, ...) is held while another server
//!   may still answer, and returned if none does.
//! - **Servers set, none answers**: `Some(None)`, which drops the query. It is
//!   never handed to the network's resolvers: a user who picked a server did so
//!   to keep their lookups off the network, so a server that is down means no
//!   DNS, not a quiet leak. **Fail closed.**
//!
//! A server is kept as its npub, not its address: the address is a hash of the
//! key, and the node needs the key itself to open a session. Each query warms
//! the server's name ([`names::warm`]), which teaches the node the key once per
//! node, so the first query finds a route.

use std::net::SocketAddrV6;
use std::sync::{Arc, Mutex, OnceLock};
use std::time::Duration;

use fips_host::names;
use fips_host::netstack::Netstack;
use fips_host::tun::Hooks;
use fips_host::LocalIdentity;

/// How long to wait for a server: the same bound the bridge gives the network's
/// resolvers. The OS resolver retries a query that got nothing.
const SERVER_TIMEOUT: Duration = Duration::from_secs(4);

const DNS_PORT: u16 = 53;

/// The configured servers, and what reaches them. Cheap to clone; clones share
/// one list.
#[derive(Clone)]
pub struct DnsOverride {
    inner: Arc<Inner>,
}

struct Inner {
    /// npubs, in the user's order.
    servers: Mutex<Vec<String>>,
    /// The node's own stack, set once [`crate::core::Core`] has built it.
    stack: OnceLock<(Netstack, LocalIdentity, tokio::runtime::Handle)>,
    timeout: Duration,
}

impl Default for DnsOverride {
    fn default() -> Self {
        Self::with_timeout(SERVER_TIMEOUT)
    }
}

impl DnsOverride {
    fn with_timeout(timeout: Duration) -> Self {
        Self {
            inner: Arc::new(Inner {
                servers: Mutex::new(Vec::new()),
                stack: OnceLock::new(),
                timeout,
            }),
        }
    }

    /// Where queries leave from: the node's own stack and identity. Until
    /// this is called, a query with servers set is dropped.
    pub fn attach(&self, stack: Netstack, me: LocalIdentity, rt: tokio::runtime::Handle) {
        let _ = self.inner.stack.set((stack, me, rt));
    }

    /// Replace the servers. Anything that is not an npub is left out; the
    /// ones kept are returned. An empty list turns servers off.
    pub fn set(&self, npubs: &[&str]) -> Vec<String> {
        let kept: Vec<String> = npubs
            .iter()
            .map(|s| s.trim())
            .filter(|s| names::mesh_addr(s).is_some())
            .map(str::to_string)
            .collect();
        *self.inner.servers.lock().unwrap() = kept.clone();
        kept
    }

    pub fn servers(&self) -> Vec<String> {
        self.inner.servers.lock().unwrap().clone()
    }

    /// Ask every server at once; the first answer from one of them with the
    /// query's id, a failure only when no server answers better in time.
    /// `None` when none replies in time.
    fn ask(&self, servers: &[String], query: &[u8]) -> Option<Vec<u8>> {
        let (stack, me, rt) = self.inner.stack.get()?;
        let addrs: Vec<SocketAddrV6> = servers
            .iter()
            .filter_map(|npub| {
                names::warm(npub);
                Some(SocketAddrV6::new(names::mesh_addr(npub)?, DNS_PORT, 0, 0))
            })
            .collect();
        let sock = stack.bind_udp(me, 0).ok()?;
        let sent = addrs
            .iter()
            .filter(|to| sock.send_to(query, **to).is_ok())
            .count();
        if sent == 0 || query.len() < 2 {
            return None;
        }
        // A fast failure (SERVFAIL, NXDOMAIN, ...) from one server is held
        // while another may still answer: a broken server must not win the
        // race against a working one. It is the answer only once every
        // server has replied, or when time runs out.
        let mut negative: Option<Vec<u8>> = None;
        let mut replied: Vec<SocketAddrV6> = Vec::new();
        let answer = rt.block_on(async {
            tokio::time::timeout(self.inner.timeout, async {
                loop {
                    let (reply, from) = sock.recv_from().await.ok()?;
                    // Only a server we asked, from its DNS port, with our id.
                    if !(addrs.contains(&from) && reply.len() >= 4 && reply[..2] == query[..2]) {
                        continue;
                    }
                    if reply[3] & 0x0f == 0 {
                        return Some(reply);
                    }
                    if !replied.contains(&from) {
                        replied.push(from);
                    }
                    negative.get_or_insert(reply);
                    if replied.len() >= sent {
                        return negative.take();
                    }
                }
            })
            .await
            .ok()
            .flatten()
        });
        answer.or(negative)
    }
}

impl Hooks for DnsOverride {
    fn relay_dns(&self, query: &[u8]) -> Option<Option<Vec<u8>>> {
        let servers = self.servers();
        if servers.is_empty() {
            return None; // stock: the network's resolvers
        }
        // Servers set: their answer, or nothing. Never the network's.
        Some(self.ask(&servers, query))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use fips_host::netstack::Config;
    use std::net::Ipv6Addr;

    const SERVER: &str = "npub1mqelkzqp4659fws35h2wvr7z9caka5ml8qddj3ssnwaulwpxdd9sdc3esw";
    const OTHER: &str = "npub10yffd020a4ag8zcy75f9pruq3rnghvvhd5hphl9s62zgp35s560qrksp9u";
    const PHONE: Ipv6Addr = Ipv6Addr::new(0xfd01, 0, 0, 0, 0, 0, 0, 1);
    const QUERY: &[u8] = b"\x12\x34query";

    /// The phone's stack and a server's, back to back: the mesh between them.
    fn phone_and_server(rt: &tokio::runtime::Runtime, server_npub: &str) -> (Netstack, Netstack) {
        let _guard = rt.enter();
        let phone_to_server = Arc::new(Mutex::new(None::<Netstack>));
        let server_to_phone = Arc::new(Mutex::new(None::<Netstack>));
        let wire = |to: Arc<Mutex<Option<Netstack>>>| -> fips_host::netstack::Egress {
            Box::new(move |p| {
                if let Some(to) = to.lock().unwrap().as_ref() {
                    let _ = to.offer(p);
                }
            })
        };
        let phone = Netstack::start(
            Config::new(PHONE),
            wire(phone_to_server.clone()),
            rt.handle(),
        );
        let server_addr = names::mesh_addr(server_npub).unwrap();
        let resolver = Netstack::start(
            Config::new(server_addr),
            wire(server_to_phone.clone()),
            rt.handle(),
        );
        *phone_to_server.lock().unwrap() = Some(resolver.clone());
        *server_to_phone.lock().unwrap() = Some(phone.clone());
        (phone, resolver)
    }

    fn servers_on(rt: &tokio::runtime::Runtime, phone: &Netstack) -> DnsOverride {
        let servers = DnsOverride::with_timeout(Duration::from_millis(500));
        servers.attach(
            phone.clone(),
            LocalIdentity::from_parts("npub1phone", PHONE),
            rt.handle().clone(),
        );
        servers
    }

    /// A server that answers every query on :53 with `reply_to(query)`.
    fn serve(
        rt: &tokio::runtime::Runtime,
        resolver: &Netstack,
        npub: &str,
        reply_to: fn(&[u8]) -> Vec<u8>,
    ) {
        let sock = resolver
            .bind_udp(&LocalIdentity::from_npub(npub).unwrap(), DNS_PORT)
            .unwrap();
        rt.spawn(async move {
            while let Ok((query, from)) = sock.recv_from().await {
                let _ = sock.send_to(&reply_to(&query), from);
            }
        });
    }

    fn runtime() -> tokio::runtime::Runtime {
        tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .build()
            .unwrap()
    }

    /// The bridge calls the hook on a plain thread, so the tests do too.
    fn relay(servers: &DnsOverride, query: &'static [u8]) -> Option<Option<Vec<u8>>> {
        let servers = servers.clone();
        std::thread::spawn(move || servers.relay_dns(query))
            .join()
            .unwrap()
    }

    #[test]
    fn no_servers_leaves_dns_to_the_network() {
        let rt = runtime();
        let (phone, _) = phone_and_server(&rt, SERVER);
        assert_eq!(relay(&servers_on(&rt, &phone), QUERY), None);
    }

    #[test]
    fn a_server_answers_over_the_mesh() {
        let rt = runtime();
        let (phone, resolver) = phone_and_server(&rt, SERVER);
        serve(&rt, &resolver, SERVER, |q| [q, b"-answer"].concat());
        let servers = servers_on(&rt, &phone);
        servers.set(&[SERVER]);
        assert_eq!(
            relay(&servers, QUERY),
            Some(Some(b"\x12\x34query-answer".to_vec()))
        );
    }

    /// The point of the setting: with a server picked and silent, the query is
    /// dropped, not handed to the network's resolvers.
    #[test]
    fn a_silent_server_fails_closed() {
        let rt = runtime();
        let (phone, _resolver) = phone_and_server(&rt, SERVER);
        let servers = servers_on(&rt, &phone);
        servers.set(&[SERVER]);
        assert_eq!(relay(&servers, QUERY), Some(None));
    }

    /// Before the node's stack exists there is no way to reach a server, and
    /// still no falling back to the network.
    #[test]
    fn servers_set_before_the_stack_still_fail_closed() {
        let servers = DnsOverride::default();
        servers.set(&[SERVER]);
        assert_eq!(relay(&servers, QUERY), Some(None));
    }

    /// Of several servers, a live one answers though another is down.
    #[test]
    fn one_live_server_is_enough() {
        let rt = runtime();
        let (phone, resolver) = phone_and_server(&rt, SERVER);
        serve(&rt, &resolver, SERVER, |q| q.to_vec());
        let servers = servers_on(&rt, &phone);
        servers.set(&[OTHER, SERVER]);
        assert_eq!(relay(&servers, QUERY), Some(Some(QUERY.to_vec())));
    }

    /// The phone and two servers; the phone's packets go to whichever
    /// server they are addressed to.
    fn phone_and_two_servers(rt: &tokio::runtime::Runtime) -> (Netstack, Netstack, Netstack) {
        let _guard = rt.enter();
        let to_phone = Arc::new(Mutex::new(None::<Netstack>));
        let servers = Arc::new(Mutex::new(Vec::<(Ipv6Addr, Netstack)>::new()));
        let routed = servers.clone();
        let phone = Netstack::start(
            Config::new(PHONE),
            Box::new(move |p: Vec<u8>| {
                let Some(dst) = p.get(24..40).and_then(|b| <[u8; 16]>::try_from(b).ok()) else {
                    return;
                };
                let dst = Ipv6Addr::from(dst);
                if let Some((_, s)) = routed.lock().unwrap().iter().find(|(a, _)| *a == dst) {
                    let _ = s.offer(p);
                }
            }),
            rt.handle(),
        );
        let back = |to: Arc<Mutex<Option<Netstack>>>| -> fips_host::netstack::Egress {
            Box::new(move |p| {
                if let Some(to) = to.lock().unwrap().as_ref() {
                    let _ = to.offer(p);
                }
            })
        };
        let mut made = Vec::new();
        for npub in [SERVER, OTHER] {
            let addr = names::mesh_addr(npub).unwrap();
            let s = Netstack::start(Config::new(addr), back(to_phone.clone()), rt.handle());
            servers.lock().unwrap().push((addr, s.clone()));
            made.push(s);
        }
        *to_phone.lock().unwrap() = Some(phone.clone());
        (phone, made.remove(0), made.remove(0))
    }

    /// An answer: the query with QR set and rcode 0.
    fn answer(q: &[u8]) -> Vec<u8> {
        let mut r = q.to_vec();
        r[2] |= 0x80;
        r[3] &= 0xf0;
        r
    }

    fn servfail(q: &[u8]) -> Vec<u8> {
        let mut r = answer(q);
        r[3] |= 2;
        r
    }

    fn slow_answer(q: &[u8]) -> Vec<u8> {
        std::thread::sleep(Duration::from_millis(150));
        answer(q)
    }

    /// A fast failure from a broken server does not beat a working server's
    /// slower answer.
    #[test]
    fn a_fast_failure_waits_for_a_slower_answer() {
        let rt = runtime();
        let (phone, good, broken) = phone_and_two_servers(&rt);
        serve(&rt, &broken, OTHER, servfail);
        serve(&rt, &good, SERVER, slow_answer);
        let servers = servers_on(&rt, &phone);
        servers.set(&[OTHER, SERVER]);
        assert_eq!(relay(&servers, QUERY), Some(Some(answer(QUERY))));
    }

    /// When every server fails, the failure is the answer, without waiting
    /// out the timeout; when the only other server is silent, it comes at
    /// the timeout instead of nothing.
    #[test]
    fn a_failure_is_the_answer_when_nothing_better_comes() {
        let rt = runtime();
        let (phone, good, broken) = phone_and_two_servers(&rt);
        serve(&rt, &broken, OTHER, servfail);
        serve(&rt, &good, SERVER, servfail);
        let servers = servers_on(&rt, &phone);
        servers.set(&[OTHER, SERVER]);
        let t = std::time::Instant::now();
        assert_eq!(relay(&servers, QUERY), Some(Some(servfail(QUERY))));
        assert!(
            t.elapsed() < Duration::from_millis(400),
            "waited {:?}",
            t.elapsed()
        );

        let rt = runtime();
        let (phone, _silent, broken) = phone_and_two_servers(&rt);
        serve(&rt, &broken, OTHER, servfail);
        let servers = servers_on(&rt, &phone);
        servers.set(&[OTHER, SERVER]);
        assert_eq!(relay(&servers, QUERY), Some(Some(servfail(QUERY))));
    }

    /// A reply to some other query is not an answer.
    #[test]
    fn a_reply_with_another_id_is_not_taken() {
        let rt = runtime();
        let (phone, resolver) = phone_and_server(&rt, SERVER);
        serve(&rt, &resolver, SERVER, |q| {
            let mut r = q.to_vec();
            r[0] ^= 0xff;
            r
        });
        let servers = servers_on(&rt, &phone);
        servers.set(&[SERVER]);
        assert_eq!(relay(&servers, QUERY), Some(None));
    }

    #[test]
    fn only_npubs_are_kept_and_empty_turns_servers_off() {
        let servers = DnsOverride::default();
        assert_eq!(
            servers.set(&[" ", "fd00::53", "npub1notakey", SERVER]),
            vec![SERVER.to_string()]
        );
        assert_eq!(servers.set(&[]), Vec::<String>::new());
        assert_eq!(relay(&servers, QUERY), None);
    }
}
