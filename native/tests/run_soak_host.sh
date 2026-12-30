#!/usr/bin/env bash
# Linux-only JNI stress test. See docs/NATIVE_DEVICE_VALIDATION.md.
set -euo pipefail
root="$(cd "$(dirname "$0")/../.." && pwd)"
: "${KOTLIN_CLASSPATH:?Set KOTLIN_CLASSPATH to the Kotlin compiler/runtime and coroutines jars}"
[[ $# -ge 2 && $# -le 4 ]] || { echo "Usage: $0 <disposable parent> <smoke|stress|full> [rounds] [largeMiB]" >&2; exit 2; }
[[ -d "$1" ]] || { echo "Test parent does not exist" >&2; exit 2; }
[[ -f "$root/native/target/release/libsolina_native.so" ]] || { echo "Build native release for Linux first" >&2; exit 2; }
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
core="$root/app/src/main/java/ir/solina/files/core"
# Only Android's error-message resource lookup is stubbed. All file operations,
# native engine, JNI/coroutine wrappers and fixture verification are real.
python3 - "$core/nativebridge" "$work/R.kt" <<'PY'
import re
import sys
from pathlib import Path
src, target = map(Path, sys.argv[1:])
names = set()
for file in src.glob("*.kt"):
    names.update(re.findall(r"R\.string\.(\w+)", file.read_text()))
target.write_text("package ir.solina.files\nobject R { object string {\n" +
                  "\n".join(f"const val {n}={i}" for i, n in enumerate(sorted(names))) + "\n}}\n")
PY
cat > "$work/tr.kt" <<'KT'
package ir.solina.files.core.i18n
fun tr(id: Int, vararg args: Any?): String = "error $id"
KT
cat > "$work/BuildConfig.kt" <<'KT'
package ir.solina.files
object BuildConfig { const val NATIVE_TOOLING = true }
KT
java -cp "$KOTLIN_CLASSPATH" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -classpath "$KOTLIN_CLASSPATH" -d "$work/soak.jar" \
  "$work/R.kt" "$work/tr.kt" "$work/BuildConfig.kt" "$core"/nativebridge/{NativeBridge,NativeScan,ScanBatches,ArchiveSink,RarSink}.kt \
  "$root/app/src/diagnostics/java/ir/solina/files/core/nativebridge/NativeSoak.kt"
java -Xms32m "-Xmx${SOLINA_SOAK_HEAP:-128m}" -Djava.library.path="$root/native/target/release" \
    -cp "$work/soak.jar:$KOTLIN_CLASSPATH" ir.solina.files.core.nativebridge.NativeSoak "$@"
