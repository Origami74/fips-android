//! The node's key: one keypair, made on first run and kept in the app's
//! private storage. It is the node's own key, not a Nostr account.

use std::path::Path;

const KEY_FILE: &str = "identity.nsec";

/// Load the node's `nsec` from `<data_dir>/identity.nsec`, making and storing
/// a new keypair the first time.
///
/// `data_dir` is the app's no-backup files dir, so the key is neither
/// readable by other apps nor copied into a backup (a restored copy on a
/// second phone would be the same node twice on the mesh). A file that exists
/// but cannot be read is an error, never a reason to make a new key.
pub fn load_or_generate(data_dir: &Path) -> anyhow::Result<String> {
    let path = data_dir.join(KEY_FILE);
    if path.exists() {
        let nsec = std::fs::read_to_string(&path)?.trim().to_string();
        if !nsec.is_empty() {
            return Ok(nsec);
        }
    }
    let id = fips::Identity::generate();
    let nsec = fips::fips_core::identity::encode_nsec(&id.keypair().secret_key());
    let tmp = path.with_extension("tmp");
    std::fs::write(&tmp, &nsec)?;
    std::fs::rename(&tmp, &path)?;
    Ok(nsec)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_key_is_made_once_and_kept() {
        let dir = tempfile::tempdir().unwrap();
        let first = load_or_generate(dir.path()).unwrap();
        assert!(first.starts_with("nsec1"));
        assert_eq!(load_or_generate(dir.path()).unwrap(), first);
    }
}
