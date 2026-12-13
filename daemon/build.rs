// Build scripts intentionally panic when required build inputs (VERSION, build-hash-inputs.txt)
// are missing or malformed.
#![allow(clippy::panic)]

use sha2::{Digest, Sha256};
use std::env;
use std::fs;
use std::path::{Path, PathBuf};

const BUILD_HASH_INPUTS_FILE: &str = "build-hash-inputs.txt";

fn read_build_hash_inputs(manifest_dir: &Path) -> Vec<String> {
    let list_path = manifest_dir.join(BUILD_HASH_INPUTS_FILE);
    let raw = fs::read_to_string(&list_path)
        .unwrap_or_else(|e| panic!("Failed to read {}: {e}", list_path.display()));
    raw.lines()
        .map(str::trim)
        .filter(|line| !line.is_empty() && !line.starts_with('#'))
        .map(str::to_string)
        .collect()
}

fn collect_files(dir: &Path, rel_prefix: &str, out: &mut Vec<(String, PathBuf)>) {
    let Ok(entries) = fs::read_dir(dir) else {
        return;
    };
    let mut children: Vec<(String, PathBuf)> = entries
        .filter_map(|e| {
            let entry = e.ok()?;
            let name = entry.file_name().to_string_lossy().into_owned();
            Some((name, entry.path()))
        })
        .collect();
    children.sort_by(|a, b| a.0.cmp(&b.0));
    for (name, path) in children {
        let rel = format!("{rel_prefix}/{name}");
        if path.is_dir() {
            collect_files(&path, &rel, out);
        } else if path.is_file() {
            out.push((rel, path));
        }
    }
}

/// Reads the `version=<major>.<minor>` setting from the repo-root VERSION file.
fn read_repo_major_minor(manifest_dir: &Path) -> String {
    let version_path = manifest_dir.join("../VERSION");
    let raw = fs::read_to_string(&version_path)
        .unwrap_or_else(|e| panic!("Failed to read {}: {e}", version_path.display()));
    let values: Vec<&str> = raw
        .lines()
        .filter_map(|line| line.trim_start().strip_prefix("version"))
        .filter_map(|rest| rest.trim_start().strip_prefix('='))
        .map(str::trim)
        .collect();
    assert!(
        values.len() == 1,
        "{} must set 'version=<major>.<minor>' exactly once",
        version_path.display()
    );
    let version = values[0];
    let mut parts = version.split('.');
    let valid = match (parts.next(), parts.next(), parts.next()) {
        (Some(major), Some(minor), None) => {
            !major.is_empty()
                && major.bytes().all(|b| b.is_ascii_digit())
                && !minor.is_empty()
                && minor.bytes().all(|b| b.is_ascii_digit())
        }
        _ => false,
    };
    assert!(
        valid,
        "Invalid version '{version}' in {} (expected <major>.<minor>)",
        version_path.display()
    );
    version.to_string()
}

fn main() {
    let manifest_dir = PathBuf::from(env::var("CARGO_MANIFEST_DIR").unwrap_or_else(|_| ".".into()));
    let static_inputs = read_build_hash_inputs(&manifest_dir);

    println!("cargo:rerun-if-env-changed=AGENTSTERM_DAEMON_BUILD_HASH");
    println!("cargo:rerun-if-changed={BUILD_HASH_INPUTS_FILE}");
    println!("cargo:rerun-if-changed=src");
    for rel in &static_inputs {
        println!("cargo:rerun-if-changed={rel}");
    }

    let major_minor = read_repo_major_minor(&manifest_dir);
    println!("cargo:rustc-env=AGENTSTERM_VERSION={major_minor}.0");

    if let Ok(override_hash) = env::var("AGENTSTERM_DAEMON_BUILD_HASH") {
        let trimmed = override_hash.trim();
        if !trimmed.is_empty() {
            println!("cargo:rustc-env=AGENTSTERM_BUILD_HASH={trimmed}");
            return;
        }
    }

    let mut files = vec![(
        BUILD_HASH_INPUTS_FILE.to_string(),
        manifest_dir.join(BUILD_HASH_INPUTS_FILE),
    )];
    for rel in &static_inputs {
        let p = manifest_dir.join(rel);
        if p.is_file() {
            files.push((rel.clone(), p));
        }
    }
    collect_files(&manifest_dir.join("src"), "src", &mut files);
    files.sort_by(|a, b| a.0.cmp(&b.0));

    let mut hasher = Sha256::new();
    for (rel, path) in &files {
        hasher.update(rel.as_bytes());
        hasher.update(b"\0");
        if let Ok(bytes) = fs::read(path) {
            hasher.update(&bytes);
        }
        hasher.update(b"\0");
    }
    let digest = hasher.finalize();
    let hex: String = digest.iter().map(|b| format!("{b:02x}")).collect();
    let build_hash = &hex[..40];
    println!("cargo:rustc-env=AGENTSTERM_BUILD_HASH={build_hash}");
}
