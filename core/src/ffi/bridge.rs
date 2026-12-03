#[cxx::bridge]
mod ffi {
    extern "Rust" {
        fn opendrive_core_version() -> &'static str;
    }
}

pub fn opendrive_core_version() -> &'static str {
    env!("CARGO_PKG_VERSION")
}
