#!/usr/bin/env bash
set -eu
bin="${ANDROID_NDK_HOME:-$ANDROID_HOME/ndk/27.2.12479018}/toolchains/llvm/prebuilt/linux-x86_64/bin"
export PATH="$bin:$PATH"
for pair in aarch64-linux-android:arm64-v8a armv7-linux-androideabi:armeabi-v7a x86_64-linux-android:x86_64; do
 t=${pair%:*}
 abi=${pair#*:}
 key=${t//-/_}
 cc=${t/armv7-/armv7a-}30-clang
 export "CC_$key=$cc" "AR_$key=llvm-ar" "CARGO_TARGET_${key^^}_LINKER=$cc"
 RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384" cargo build --locked --release --manifest-path native/Cargo.toml --target "$t"
 mkdir -p app/build/rust/$abi
 llvm-strip -o app/build/rust/$abi/libruinn.so native/target/$t/release/libruinn.so
done
