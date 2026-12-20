use pb_rs::ConfigBuilder;
use pb_rs::types::FileDescriptor;
use std::path::Path;

pub fn generate(schema: &str) {
    println!("cargo:rerun-if-changed={schema}");
    // Cargo can run a build script for all four ABIs at once. Each invocation
    // owns its OUT_DIR. Never append to a module index in the source tree.
    let output = std::env::var("OUT_DIR").expect("Cargo did not provide OUT_DIR");
    let index = Path::new(&output).join("mod.rs");
    // pb-rs consults its previous index even though we include only the
    // generated message. An interrupted write can leave an incomplete line.
    if let Err(err) = std::fs::remove_file(index)
        && err.kind() != std::io::ErrorKind::NotFound
    {
        panic!("Cannot remove incomplete protobuf module index: {err}");
    }
    let config = ConfigBuilder::new(&[schema], None, Some(&output.as_str()), &["."])
        .expect("Cannot configure protobuf generator")
        .headers(false)
        .single_module(true)
        .dont_use_cow(true)
        .generate_getters(true)
        .build();
    FileDescriptor::run(&config).expect("Cannot generate protobuf messages");
}
