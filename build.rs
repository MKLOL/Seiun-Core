fn main() {
    println!("cargo:rerun-if-changed=native");
    cc::Build::new()
        .cpp(true)
        .std("c++17")
        .include("native/include")
        .file("native/study.cpp")
        .compile("sui_study");
}
