//! Binary shim; the program starts in `run_main` in `cli/mod.rs`.

fn main() -> std::process::ExitCode {
    agentsterm_daemon::run_main()
}
