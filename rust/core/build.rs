fn main() {
    if std::env::var("CARGO_CFG_TARGET_OS").as_deref() == Ok("android")
        && std::env::var("CARGO_CFG_TARGET_ARCH").as_deref() == Ok("arm")
    {
        println!("cargo:rustc-link-arg-cdylib=-Wl,--wrap=dl_iterate_phdr");
    }
    println!("cargo:rerun-if-changed=build.rs");
}
