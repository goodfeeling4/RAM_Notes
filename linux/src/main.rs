mod app;
mod crypto;
mod editor;
mod models;
mod storage;
mod style;
mod sync;
mod timer_window;

fn main() {
    let args: Vec<String> = std::env::args().collect();
    if args.iter().any(|a| a == "--daemon") {
        sync::run_daemon(&storage::default_data_dir());
        return;
    }
    let start_timer_only = args.iter().any(|a| a == "--timer");
    app::run(start_timer_only);
}
