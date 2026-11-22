fn main() {
    cxx_build::bridge("src/ffi/bridge.rs")
        .include("include")
        .std("c++17")
        .compile("opendrive-bridge");

    println!("cargo:rerun-if-changed=src/ffi/bridge.rs");
    println!("cargo:rerun-if-changed=include/");
}
