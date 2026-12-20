#[path = "../include/codegen.rs"]
mod codegen;
#[path = "../include/protobuf.rs"]
mod protobuf;

fn main() {
    codegen::gen_cxx_binding("core-rs");
    protobuf::generate("resetprop/proto/persistent_properties.proto");
}
