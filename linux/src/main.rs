mod app;
mod editor;
mod models;
mod storage;
mod style;
mod sync;
mod timer_window;

fn main() {
    let start_timer_only = std::env::args().any(|a| a == "--timer");
    app::run(start_timer_only);
}
