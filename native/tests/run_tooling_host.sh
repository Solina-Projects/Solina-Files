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
    "$core"/image/{PngChunks,ImageLimits,ImageGeometry}.kt
    "$core"/media/FontInfo.kt
    "$core"/native/{ElfFile,Arm64Disassembler}.kt
    "$core"/pdf/{PdfFilters,PdfLexer,PdfObjects,PdfNativeObjects,PdfNativeIndex,PdfFile,PdfWriter,PdfSecurity,PdfPageTree,PdfMerger}.kt
    "$core"/pdf/view/{PdfBidiOrder,PdfSearch,PdfTextLayout,PdfDocument,Pdfium}.kt
    "$core"/docs/{OfficePreview,SvgPathCodec,JsonTool,JsonNative}.kt
    "$core"/fs/{FileAccess,StagedWrite}.kt
    "$core"/compare/{TextDiffEngine,ArchiveDiffEngine}.kt
    "$core"/dex/{SmaliFlow,SmaliFlowNative,SmaliOutline,SmaliRefs,SmaliText}.kt
    "$core"/res/AxmlDecoder.kt
    "$core"/sys/BootImage.kt
    "$core"/text/{TextEncoding,TextPager,TextLiteral,TextBatch}.kt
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
# Only Android's FsUtil link calls are adapted to the host; real FileAccess
# and staged writes below use actual files. Include an Android-compatible
# org.json jar in KOTLIN_CLASSPATH for the compatibility parser.
cat > "$work/FsUtil.kt" <<'KT'
package ir.solina.files.core.fs
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
object FsUtil {
    fun isSymlink(file: File): Boolean = Files.isSymbolicLink(file.toPath())
    fun exists(file: File, access: FileAccess): Boolean = file.exists() || access.isSymlink(file)
    fun createSymlink(link: File, target: String) { Files.createSymbolicLink(link.toPath(), Paths.get(target)) }
}
KT
# Progress values only, no Android behavior. Extract the actual sealed
# declarations and CopyResult model from project sources.
python3 - "$work/Progress.kt" "$core/fs/FileOperations.kt" <<'PYMODEL'
from pathlib import Path
import sys
out, source = map(Path, sys.argv[1:])
s = source.read_text()
a=s.index("sealed interface OpProgress")
b=s.index("enum class Conflict", a)
out.write_text("package ir.solina.files.core.fs\nclass CopyResult\n"+s[a:b])
PYMODEL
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
