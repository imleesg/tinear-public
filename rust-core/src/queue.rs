use std::{
    fs,
    path::{Path, PathBuf},
};

pub fn is_audio(p: &Path) -> bool {
    p.extension()
        .is_some_and(|e| e.eq_ignore_ascii_case("flac") || e.eq_ignore_ascii_case("dsf"))
}

// Never walk above the selected Android volume.
pub fn volume(folder: &Path) -> PathBuf {
    for prefix in ["/storage/emulated", "/mnt/media_rw", "/storage"] {
        if let Ok(suffix) = folder.strip_prefix(prefix) {
            if let Some(first) = suffix.iter().next() {
                return Path::new(prefix).join(first);
            }
        }
    }
    if folder.starts_with("/sdcard") {
        return "/sdcard".into();
    }
    folder.to_path_buf()
}

fn ordered(paths: &mut [PathBuf]) {
    paths.sort_by_cached_key(|p| (p.to_string_lossy().to_lowercase(), p.clone()))
}
fn contents(dir: &Path, children: &mut Vec<PathBuf>) -> Vec<PathBuf> {
    let mut tracks = vec![];
    if let Ok(entries) = fs::read_dir(dir) {
        for e in entries.flatten() {
            if e.file_name().to_string_lossy().starts_with('.') {
                continue;
            }
            let Ok(ty) = e.file_type() else { continue };
            if ty.is_dir() {
                children.push(e.path())
            } else if ty.is_file() && is_audio(&e.path()) {
                tracks.push(e.path())
            }
        }
    }
    ordered(&mut tracks);
    tracks
}

pub fn first(target: &Path) -> Option<Vec<PathBuf>> {
    let mut tracks = contents(target.parent()?, &mut vec![]);
    let at = tracks.iter().position(|p| p == target)?;
    tracks.rotate_left(at);
    Some(tracks)
}

// Folder-first ordering. Wrap once to folders preceding the selected folder.
pub fn remaining(root: &Path, start: &Path, cancel: impl Fn() -> bool) -> Vec<PathBuf> {
    let mut stack = vec![root.to_owned()];
    let mut groups = vec![];
    while let Some(dir) = stack.pop() {
        if cancel() {
            return vec![];
        }
        let tracks = contents(&dir, &mut stack);
        if dir != start && !tracks.is_empty() {
            groups.push((dir, tracks))
        }
    }
    let key = |d: &Path| (d.to_string_lossy().to_lowercase(), d.to_owned());
    let pivot = key(start);
    groups.sort_by_cached_key(|(dir, _)| {
        let k = key(dir);
        (k < pivot, k)
    });
    groups.into_iter().flat_map(|(_, v)| v).collect()
}


// Manual queue additions never interrupt or replace the currently playing track.
pub fn enqueue(entries: &mut Vec<PathBuf>, current: usize, path: PathBuf, next: bool) {
    let index = if next && !entries.is_empty() {
        (current + 1).min(entries.len())
    } else {
        entries.len()
    };
    entries.insert(index, path);
}

// Files explicitly queued while the background volume scan was running
// must not be duplicated by the scan.
pub fn merge_discovered(entries: &mut Vec<PathBuf>, discovered: Vec<PathBuf>) {
    let mut seen: std::collections::HashSet<PathBuf> = entries.iter().cloned().collect();
    entries.extend(discovered.into_iter().filter(|p| seen.insert(p.clone())));
}

pub fn retain_current(entries: &mut Vec<PathBuf>, current: usize) {
    if let Some(path) = entries.get(current).cloned() {
        entries.clear();
        entries.push(path);
    } else {
        entries.clear();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn disk() {
        for root in [
            "/storage/emulated/0",
            "/storage/1234-ABCD",
            "/mnt/media_rw/1234-ABCD",
            "/sdcard",
        ] {
            assert_eq!(volume(&Path::new(root).join("Music/D")), Path::new(root));
        }
    }
    #[test]
    fn manual_queue_order_and_scan_merge() {
        let mut q: Vec<PathBuf> = ["a.flac", "b.flac", "c.flac"].map(PathBuf::from).to_vec();
        enqueue(&mut q, 1, PathBuf::from("next.dsf"), true);
        enqueue(&mut q, 1, PathBuf::from("tail.flac"), false);
        merge_discovered(&mut q, ["tail.flac", "other.flac", "other.flac"].map(PathBuf::from).to_vec());
        assert_eq!(q, ["a.flac", "b.flac", "next.dsf", "c.flac", "tail.flac", "other.flac"].map(PathBuf::from));
        assert_eq!(q[1], PathBuf::from("b.flac"));
        retain_current(&mut q, 1);
        assert_eq!(q, [PathBuf::from("b.flac")]);
        q.clear();
        enqueue(&mut q, 0, PathBuf::from("first.flac"), true);
        assert_eq!(q, [PathBuf::from("first.flac")]);
    }
    #[test]
    fn sequence() {
        let r = std::env::temp_dir().join(format!("carflac-test-{}", std::process::id()));
        fs::create_dir(&r).unwrap();
        for name in [
            "A/1.flac",
            "B/01.flac",
            "B/02.dsf",
            "B/03.flac",
            "C/sub/a.flac",
            "C/sub/B.DSF",
            "C/.skip.flac",
            "D/a.txt",
            ".h/a.flac",
        ] {
            let f = r.join(name);
            fs::create_dir_all(f.parent().unwrap()).unwrap();
            fs::write(f, []).unwrap();
        }
        std::os::unix::fs::symlink(&r, r.join("C/loop")).unwrap();
        let mut q = first(&r.join("B/02.dsf")).unwrap();
        q.extend(remaining(&r, &r.join("B"), || false));
        assert_eq!(
            q,
            [
                "B/02.dsf",
                "B/03.flac",
                "B/01.flac",
                "C/sub/a.flac",
                "C/sub/B.DSF",
                "A/1.flac"
            ]
            .map(|n| r.join(n))
        );
        assert!(remaining(&r, &r.join("B"), || true).is_empty());
        fs::remove_dir_all(r).unwrap();
    }
}
