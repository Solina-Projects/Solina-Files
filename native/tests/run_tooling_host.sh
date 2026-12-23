#!/usr/bin/env bash
# Linux host tests for real release JNI; only Android resources/annotations are
# stubbed. Build the host release library and supply compiler/runtime/JUnit jars.
set -euo pipefail
root="$(cd "$(dirname "$0")/../.." && pwd)"
: "${KOTLIN_CLASSPATH:?Set KOTLIN_CLASSPATH to Kotlin compiler/runtime, coroutines, annotations, JUnit and Hamcrest jars}"
lib="$root/native/target/release/libsolina_native.so"
[[ -f "$lib" ]] || { echo "Build native release for Linux first" >&2; exit 2; }
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
core="$root/app/src/main/java/ir/solina/files/core"
sources=(
    "$core"/nativebridge/*.kt
    "$core"/hex/{HexCodec,ChunkedSearch}.kt
    "$core"/ninepatch/NinePatch.kt
    "$core"/image/{PngChunks,ImageLimits}.kt
    "$core"/media/FontInfo.kt
    "$core"/native/{ElfFile,Arm64Disassembler}.kt
    "$core"/pdf/{PdfFilters,PdfLexer,PdfObjects,PdfNativeObjects,PdfNativeIndex,PdfFile,PdfWriter,PdfSecurity}.kt
    "$core"/docs/{OfficePreview,SvgPathCodec}.kt
    "$core"/res/AxmlDecoder.kt
    "$core"/sys/BootImage.kt
    "$core"/text/{TextEncoding,TextPager}.kt
    "$core"/apk/Il2CppMetadata.kt
    "$core"/archive/PayloadBin.kt
)
python3 - "$work/R.kt" "${sources[@]}" <<'PY'
import re
import sys
from pathlib import Path
out, *source = map(Path, sys.argv[1:])
names = set()
for p in source:
    names.update(re.findall(r"R\.string\.(\w+)", p.read_text()))
out.write_text("package ir.solina.files\nobject R { object string {\n" +
               "\n".join(f"const val {n}={i}" for i, n in enumerate(sorted(names))) + "\n}}\n")
PY
cat > "$work/tr.kt" <<'KT'
package ir.solina.files.core.i18n
fun tr(id: Int, vararg args: Any?): String = "error $id"
KT
cat > "$work/BuildConfig.kt" <<'KT'
package ir.solina.files
object BuildConfig { const val NATIVE_TOOLING = true; const val NATIVE_IMAGE = true }
KT
cat > "$work/StringRes.kt" <<'KT'
package androidx.annotation
annotation class StringRes
KT
java -cp "$KOTLIN_CLASSPATH" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -classpath "$KOTLIN_CLASSPATH" -d "$work/tooling.jar" \
  "$work/"*.kt "${sources[@]}" \
  "$root/app/src/test/java/ir/solina/files/core/nativebridge/NativeToolingTest.kt"
java -Xmx512m -Dsolina.requireNative=true -Djava.library.path="$(dirname "$lib")" \
  -cp "$work/tooling.jar:$KOTLIN_CLASSPATH" org.junit.runner.JUnitCore \
  ir.solina.files.core.nativebridge.NativeToolingTest
