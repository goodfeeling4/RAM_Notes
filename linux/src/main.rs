mod app;
mod crypto;
mod editor;
mod icons;
mod install;
mod markdown_editor;
mod models;
mod popup;
mod storage;
mod style;
mod sync;
mod tbar;
mod timer_window;
mod wallpaper;

use std::path::PathBuf;

fn main() {
    let args: Vec<String> = std::env::args().collect();

    if args.iter().any(|a| a == "--help" || a == "-h") {
        install::print_help();
        return;
    }
    if args.iter().any(|a| a == "--install") {
        std::process::exit(install::run_install_cli(&args));
    }
    if args.iter().any(|a| a == "--uninstall") {
        std::process::exit(install::run_uninstall_cli());
    }

    let data_dir = storage::default_data_dir();

    if args.iter().any(|a| a == "--daemon") {
        sync::run_daemon(&data_dir);
        return;
    }
    if args.iter().any(|a| a == "--tbar-overlay") {
        tbar::run_overlay(&data_dir);
        return;
    }
    if let Some(pos) = args.iter().position(|a| a == "--tbar") {
        tbar::handle_tbar_cli(&data_dir, args.get(pos + 1).map(String::as_str));
        return;
    }
    if let Some(pos) = args.iter().position(|a| a == "--render-wallpaper") {
        let out = args.get(pos + 1).map(PathBuf::from);
        let state = storage::load_state(&data_dir);
        match wallpaper::render_and_apply_state(&data_dir, &state, true, out.as_deref()) {
            Ok(rendered_notes) => {
                if rendered_notes {
                    println!("Wallpaper rendered.");
                } else {
                    println!("No active tasks; clean wallpaper applied.");
                }
            }
            Err(e) => {
                eprintln!("Failed to render wallpaper: {e}");
                std::process::exit(1);
            }
        }
        return;
    }
    if args.iter().any(|a| a == "--wallpaper-on") {
        wallpaper::set_wallpaper_enabled(&data_dir, true);
        if wallpaper::real_session_active() {
            let state = storage::load_state(&data_dir);
            if let Err(e) = wallpaper::render_and_apply_state(&data_dir, &state, true, None) {
                eprintln!("Failed to enable wallpaper: {e}");
                std::process::exit(1);
            }
        }
        return;
    }
    if args.iter().any(|a| a == "--wallpaper-off") {
        wallpaper::set_wallpaper_enabled(&data_dir, false);
        if let Err(e) = wallpaper::apply_clean_wallpaper(&data_dir) {
            eprintln!("Failed to disable wallpaper: {e}");
            std::process::exit(1);
        }
        return;
    }

    let start_timer_only = args.iter().any(|a| a == "--timer");
    app::run(start_timer_only);
}
