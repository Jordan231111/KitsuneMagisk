use crate::codegen::gen_cxx_binding;

#[path = "../include/codegen.rs"]
mod codegen;

fn main() {
    gen_cxx_binding("base-rs");

    let target_os = std::env::var("CARGO_CFG_TARGET_OS").unwrap_or_default();
    if target_os != "android" {
        for path in [
            "base.cpp",
            "include",
            "../include",
            "../../out/generated/flags.h",
            "../external/cxx-rs/include",
        ] {
            println!("cargo:rerun-if-changed={path}");
        }
        let mut build = cc::Build::new();
        build
            .cpp(true)
            .std("c++23")
            .define("_GNU_SOURCE", None)
            .include("include")
            .include("../include")
            .include("../../out/generated")
            .include("../external/cxx-rs/include")
            .file("base.cpp")
            .file("base-rs.cpp")
            .warnings(false)
            .compile("base_cxx");
    }
}
