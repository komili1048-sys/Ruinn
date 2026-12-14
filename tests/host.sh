#!/usr/bin/env bash
set -euo pipefail
cargo build --manifest-path native/Cargo.toml --locked --release
mkdir -p build/host
javac -d build/host tests/*.java
python3 - "$@" <<'PY'
import subprocess,resource,sys
subprocess.run(['java','-Xmx128m','-Djava.library.path=native/target/release','-cp','build/host','app.ruinn.android.Link',*sys.argv[1:]],check=True,timeout=900)
print("peak RSS (KiB)",resource.getrusage(resource.RUSAGE_CHILDREN).ru_maxrss)
PY
if [[ $# == 0 ]]; then
  java -Djava.library.path=native/target/release -cp build/host app.ruinn.android.Batch
  java -Djava.library.path=native/target/release -cp build/host app.ruinn.android.Resume
  java -Djava.library.path=native/target/release -cp build/host app.ruinn.android.Fanout
fi
