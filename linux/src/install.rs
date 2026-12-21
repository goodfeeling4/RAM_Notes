use crate::storage::default_data_dir;
use std::fs;
use std::os::unix::fs::PermissionsExt;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};

pub const APP_ID: &str = "com.ramnotes.linux";
pub const APP_ICON_SVG: &str = include_str!("../assets/com.ramnotes.linux.svg");
const DESKTOP_ENTRY_TEMPLATE: &str = include_str!("../assets/com.ramnotes.linux.desktop");
const SYSTEMD_SERVICE_TEMPLATE: &str = include_str!("../assets/ram-notesd.service");

#[derive(Debug, Clone)]
pub struct InstallPaths {
    pub bin_dir: PathBuf,
    pub bin_path: PathBuf,
    pub applications_dir: PathBuf,
    pub desktop_path: PathBuf,
    pub hicolor_dir: PathBuf,
    pub icon_path: PathBuf,
    pub service_path: PathBuf,
}

impl InstallPaths {
    pub fn from_env() -> Result<Self, String> {
        let home = std::env::var_os("HOME")
            .filter(|v| !v.is_empty())
            .map(PathBuf::from)
            .ok_or_else(|| "HOME environment variable is not set.".to_string())?;
        let data_home = std::env::var_os("XDG_DATA_HOME")
            .filter(|v| !v.is_empty())
            .map(PathBuf::from)
            .unwrap_or_else(|| home.join(".local/share"));
        let config_home = std::env::var_os("XDG_CONFIG_HOME")
            .filter(|v| !v.is_empty())
            .map(PathBuf::from)
            .unwrap_or_else(|| home.join(".config"));
        Ok(Self::for_roots(&home, &data_home, &config_home))
    }

    pub fn for_roots(home: &Path, data_home: &Path, config_home: &Path) -> Self {
        let bin_dir = home.join(".local/bin");
        let applications_dir = data_home.join("applications");
        let hicolor_dir = data_home.join("icons/hicolor");
        let systemd_user_dir = config_home.join("systemd/user");
        Self {
            bin_path: bin_dir.join("ram-notes"),
            bin_dir,
            desktop_path: applications_dir.join(format!("{APP_ID}.desktop")),
            applications_dir,
            icon_path: hicolor_dir.join(format!("scalable/apps/{APP_ID}.svg")),
            hicolor_dir,
            service_path: systemd_user_dir.join(crate::sync::DAEMON_SERVICE),
        }
    }
}

#[derive(Debug, Clone)]
pub struct InstallReport {
    pub bin_copied: bool,
    pub daemon_enabled: bool,
    pub daemon_warning: Option<String>,
    pub path_contains_bin_dir: bool,
}

fn is_safe_bare_desktop_char(c: char) -> bool {
    c.is_ascii_alphanumeric() || matches!(c, '/' | '.' | '_' | '-')
}

pub fn escape_desktop_exec_path(path: &Path) -> String {
    let raw = path.to_string_lossy();
    let escaped_pct = raw.replace('%', "%%");
    if !escaped_pct.is_empty() && escaped_pct.chars().all(is_safe_bare_desktop_char) {
        return escaped_pct;
    }
    let mut out = String::with_capacity(escaped_pct.len() + 4);
    out.push('"');
    for ch in escaped_pct.chars() {
        if matches!(ch, '"' | '`' | '$' | '\\') {
            out.push('\\');
        }
        out.push(ch);
    }
    out.push('"');
    out
}

pub fn escape_systemd_exec_path(path: &Path) -> String {
    let raw = path.to_string_lossy();
    if !raw.is_empty() && raw.chars().all(is_safe_bare_desktop_char) {
        return raw.into_owned();
    }
    let mut out = String::with_capacity(raw.len() + 4);
    out.push('"');
    for ch in raw.chars() {
        if matches!(ch, '"' | '\\') {
            out.push('\\');
        }
        out.push(ch);
    }
    out.push('"');
    out
}

pub fn render_desktop_entry(bin_path: &Path) -> String {
    let exec = escape_desktop_exec_path(bin_path);
    DESKTOP_ENTRY_TEMPLATE.replace("@BIN_PATH@", &exec)
}

pub fn render_systemd_service(bin_path: &Path) -> String {
    let exec = escape_systemd_exec_path(bin_path);
    SYSTEMD_SERVICE_TEMPLATE.replace("@BIN_PATH@", &exec)
}

fn set_mode(path: &Path, mode: u32) -> Result<(), String> {
    let perms = fs::Permissions::from_mode(mode);
    fs::set_permissions(path, perms)
        .map_err(|e| format!("Failed to set permissions on {}: {e}", path.display()))
}

fn copy_binary_atomic(src: &Path, dst: &Path) -> Result<bool, String> {
    if let Some(parent) = dst.parent() {
        fs::create_dir_all(parent)
            .map_err(|e| format!("Failed to create {}: {e}", parent.display()))?;
    }

    if let (Ok(src_canon), Ok(dst_canon)) = (fs::canonicalize(src), fs::canonicalize(dst)) {
        if src_canon == dst_canon {
            set_mode(dst, 0o755)?;
            return Ok(false);
        }
    }

    let tmp = dst.with_file_name(format!(".ram-notes.tmp.{}", std::process::id()));
    if let Err(e) = fs::copy(src, &tmp) {
        let _ = fs::remove_file(&tmp);
        return Err(format!(
            "Failed to copy {} to {}: {e}",
            src.display(),
            tmp.display()
        ));
    }
    if let Err(e) = set_mode(&tmp, 0o755) {
        let _ = fs::remove_file(&tmp);
        return Err(e);
    }
    if let Err(e) = fs::rename(&tmp, dst) {
        let _ = fs::remove_file(&tmp);
        return Err(format!("Failed to install binary to {}: {e}", dst.display()));
    }
    Ok(true)
}

fn write_file_mode(path: &Path, content: &str, mode: u32) -> Result<(), String> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent)
            .map_err(|e| format!("Failed to create {}: {e}", parent.display()))?;
    }
    fs::write(path, content.as_bytes())
        .map_err(|e| format!("Failed to write {}: {e}", path.display()))?;
    set_mode(path, mode)?;
    Ok(())
}

fn path_env_contains(dir: &Path) -> bool {
    let dir_canon = fs::canonicalize(dir).unwrap_or_else(|_| dir.to_path_buf());
    std::env::var_os("PATH")
        .map(|val| {
            std::env::split_paths(&val).any(|entry| {
                let entry_canon = fs::canonicalize(&entry).unwrap_or(entry);
                entry_canon == dir_canon
            })
        })
        .unwrap_or(false)
}

fn run_quiet_tool(program: &str, args: &[&Path]) {
    let _ = Command::new(program)
        .args(args.iter().map(|p| p.as_os_str()))
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .status();
}

fn configure_systemd_daemon() -> Result<(), String> {
    let reload = Command::new("systemctl")
        .args(["--user", "daemon-reload"])
        .output()
        .map_err(|e| format!("Could not run systemctl: {e}"))?;
    if !reload.status.success() {
        let err = String::from_utf8_lossy(&reload.stderr).trim().to_string();
        return Err(if err.is_empty() {
            "systemctl --user daemon-reload failed".to_string()
        } else {
            err
        });
    }

    let enable = Command::new("systemctl")
        .args(["--user", "enable", crate::sync::DAEMON_SERVICE])
        .output()
        .map_err(|e| format!("Could not enable {}: {e}", crate::sync::DAEMON_SERVICE))?;
    if !enable.status.success() {
        let err = String::from_utf8_lossy(&enable.stderr).trim().to_string();
        return Err(if err.is_empty() {
            format!("systemctl --user enable {} failed", crate::sync::DAEMON_SERVICE)
        } else {
            err
        });
    }

    let restart = Command::new("systemctl")
        .args(["--user", "restart", crate::sync::DAEMON_SERVICE])
        .output()
        .map_err(|e| format!("Could not start {}: {e}", crate::sync::DAEMON_SERVICE))?;
    if !restart.status.success() {
        let err = String::from_utf8_lossy(&restart.stderr).trim().to_string();
        return Err(if err.is_empty() {
            format!("systemctl --user restart {} failed", crate::sync::DAEMON_SERVICE)
        } else {
            err
        });
    }
    Ok(())
}

pub fn install_to_paths(
    src_bin: &Path,
    paths: &InstallPaths,
    install_daemon: bool,
    run_hooks: bool,
) -> Result<InstallReport, String> {
    let bin_copied = copy_binary_atomic(src_bin, &paths.bin_path)?;
    write_file_mode(&paths.icon_path, APP_ICON_SVG, 0o644)?;
    write_file_mode(
        &paths.desktop_path,
        &render_desktop_entry(&paths.bin_path),
        0o644,
    )?;

    if install_daemon {
        write_file_mode(
            &paths.service_path,
            &render_systemd_service(&paths.bin_path),
            0o644,
        )?;
    }

    let mut daemon_enabled = false;
    let mut daemon_warning = None;
    if run_hooks {
        run_quiet_tool("update-desktop-database", &[paths.applications_dir.as_path()]);
        if paths.hicolor_dir.join("index.theme").exists() {
            let _ = Command::new("gtk-update-icon-cache")
                .args(["-f", "-t"])
                .arg(&paths.hicolor_dir)
                .stdout(Stdio::null())
                .stderr(Stdio::null())
                .status();
        }
        if install_daemon {
            match configure_systemd_daemon() {
                Ok(()) => daemon_enabled = true,
                Err(e) => daemon_warning = Some(e),
            }
        }
    }

    Ok(InstallReport {
        bin_copied,
        daemon_enabled,
        daemon_warning,
        path_contains_bin_dir: path_env_contains(&paths.bin_dir),
    })
}

pub fn uninstall_from_paths(paths: &InstallPaths, run_hooks: bool) -> Result<Vec<PathBuf>, String> {
    if run_hooks {
        let _ = Command::new("systemctl")
            .args(["--user", "disable", "--now", crate::sync::DAEMON_SERVICE])
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .status();
    }

    let mut removed = Vec::new();
    for target in [
        &paths.service_path,
        &paths.desktop_path,
        &paths.icon_path,
        &paths.bin_path,
    ] {
        if target.exists() {
            fs::remove_file(target)
                .map_err(|e| format!("Failed to remove {}: {e}", target.display()))?;
            removed.push(target.clone());
        }
    }

    if run_hooks {
        let _ = Command::new("systemctl")
            .args(["--user", "daemon-reload"])
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .status();
        run_quiet_tool("update-desktop-database", &[paths.applications_dir.as_path()]);
    }

    Ok(removed)
}

pub fn run_install_cli(args: &[String]) -> i32 {
    let install_daemon = !args.iter().any(|a| a == "--no-daemon");
    let exe = match std::env::current_exe() {
        Ok(p) => p,
        Err(e) => {
            eprintln!("Failed to locate current executable: {e}");
            return 1;
        }
    };
    let paths = match InstallPaths::from_env() {
        Ok(p) => p,
        Err(e) => {
            eprintln!("{e}");
            return 1;
        }
    };

    match install_to_paths(&exe, &paths, install_daemon, true) {
        Ok(report) => {
            if report.bin_copied {
                println!("Installed binary:  {}", paths.bin_path.display());
            } else {
                println!("Verified binary:   {}", paths.bin_path.display());
            }
            println!("Installed icon:    {}", paths.icon_path.display());
            println!("Installed desktop: {}", paths.desktop_path.display());
            if install_daemon {
                println!("Installed service: {}", paths.service_path.display());
                if report.daemon_enabled {
                    println!(
                        "Background daemon: enabled and running ({})",
                        crate::sync::DAEMON_SERVICE
                    );
                } else if let Some(warn) = report.daemon_warning {
                    eprintln!("Note: background daemon not started automatically ({warn})");
                }
            }
            if !report.path_contains_bin_dir {
                println!(
                    "Tip: {} is not in your shell $PATH. Add it to ~/.bashrc if you want to run `ram-notes` in a terminal:",
                    paths.bin_dir.display()
                );
                println!("  export PATH=\"$HOME/.local/bin:$PATH\"");
            }
            println!("Launcher ready: press Super (Windows key), search \"RAM-Notes\", and press Enter.");
            0
        }
        Err(e) => {
            eprintln!("Installation failed: {e}");
            1
        }
    }
}

pub fn run_uninstall_cli() -> i32 {
    let paths = match InstallPaths::from_env() {
        Ok(p) => p,
        Err(e) => {
            eprintln!("{e}");
            return 1;
        }
    };

    match uninstall_from_paths(&paths, true) {
        Ok(removed) => {
            if removed.is_empty() {
                println!("RAM-Notes is not currently installed in ~/.local.");
            } else {
                for p in removed {
                    println!("Removed: {}", p.display());
                }
            }
            println!(
                "User notes & database preserved at: {}",
                default_data_dir().display()
            );
            0
        }
        Err(e) => {
            eprintln!("Uninstall failed: {e}");
            1
        }
    }
}

pub fn print_help() {
    println!(
        "\
RAM-Notes (Linux)

USAGE:
  ram-notes [FLAG]

FLAGS:
  (no flag)                  Launch the RAM-Notes desktop app
  --install                  Install binary, desktop launcher entry, icon, and systemd user daemon
  --install --no-daemon      Install binary, desktop launcher entry, and icon without systemd daemon
  --uninstall                Remove installed binary, desktop entry, icon, and systemd user daemon
  --timer                    Launch the focus timer window only
  --daemon                   Run the background LAN sync + wallpaper lock/unlock daemon
  --tbar [MINS|stop]         Start/update or stop the Wayland top-bar timer overlay
  --tbar-overlay             Run the wlr-layer-shell top-bar overlay process
  --render-wallpaper [PATH]  Render active tasks onto desktop wallpaper
  --wallpaper-on             Enable desktop wallpaper task rendering
  --wallpaper-off            Disable desktop wallpaper task rendering
  -h, --help                 Show this help message"
    );
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::models::now_ms;

    #[test]
    fn install_and_uninstall_roundtrip_in_temp_prefix() {
        let root = std::env::temp_dir().join(format!("ram_notes_install_test_{}", now_ms()));
        let home = root.join("home");
        let data_home = home.join(".local/share");
        let config_home = home.join(".config");
        fs::create_dir_all(&home).unwrap();

        let fake_src = root.join("ram-notes-build");
        fs::write(&fake_src, b"#!/bin/sh\necho ok\n").unwrap();

        let paths = InstallPaths::for_roots(&home, &data_home, &config_home);
        let report = install_to_paths(&fake_src, &paths, true, false).unwrap();
        assert!(report.bin_copied);
        assert!(paths.bin_path.exists());
        assert!(paths.icon_path.exists());
        assert!(paths.desktop_path.exists());
        assert!(paths.service_path.exists());

        let mode = fs::metadata(&paths.bin_path).unwrap().permissions().mode() & 0o777;
        assert_eq!(mode, 0o755);

        let desktop = fs::read_to_string(&paths.desktop_path).unwrap();
        assert!(desktop.contains("Name=RAM-Notes"));
        assert!(desktop.contains("Icon=com.ramnotes.linux"));
        assert!(desktop.contains("StartupWMClass=com.ramnotes.linux"));
        assert!(desktop.contains(&format!("Exec={}", paths.bin_path.display())));
        assert!(desktop.contains(&format!("Exec={} --timer", paths.bin_path.display())));
        assert!(!desktop.contains("@BIN_PATH@"));

        let service = fs::read_to_string(&paths.service_path).unwrap();
        assert!(service.contains(&format!("ExecStart={} --daemon", paths.bin_path.display())));
        assert!(!service.contains("@BIN_PATH@"));

        let svg = fs::read_to_string(&paths.icon_path).unwrap();
        assert!(svg.contains("<svg") && svg.contains("#2563EB"));

        let removed = uninstall_from_paths(&paths, false).unwrap();
        assert_eq!(removed.len(), 4);
        assert!(!paths.bin_path.exists());
        assert!(!paths.icon_path.exists());
        assert!(!paths.desktop_path.exists());
        assert!(!paths.service_path.exists());

        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn desktop_exec_escapes_spaces_and_percent() {
        let p = Path::new("/home/My User/100%Apps/ram-notes");
        let escaped = escape_desktop_exec_path(p);
        assert_eq!(escaped, "\"/home/My User/100%%Apps/ram-notes\"");
    }
}
