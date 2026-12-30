fn main() {
    println!("cargo:rustc-link-lib=static=c++_static");
    println!("cargo:rustc-link-lib=static=c++abi");
    // Keep versioned ARM EABI compiler helpers private to this cdylib.
    // Otherwise lld tries to export LIBC_N from the compiler-builtins archive.
    if std::env::var("CARGO_CFG_TARGET_OS").as_deref() == Ok("android")
        && std::env::var("CARGO_CFG_TARGET_ARCH").as_deref() == Ok("arm")
    {
        println!("cargo:rustc-link-arg=-Wl,--exclude-libs,ALL");
    }
}
