#!/usr/bin/env bash
# Linux host tests for real release JNI; Android framework and unused
# platform-specific dependencies are stubbed. Build the host release library and supply compiler/runtime/JUnit jars.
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
    "$core"/../feature/editor/EditorLogic.kt
    "$core"/hex/{HexCodec,ChunkedSearch,HexDocument,HexEditNative}.kt
    "$core"/markdown/MarkdownLinks.kt
    "$core"/tools/FileSplitter.kt
    "$core"/rename/BatchRename.kt
    "$core"/model/FileItem.kt
    "$core"/ninepatch/NinePatch.kt
    "$core"/image/{PngChunks,ImageLimits,ImageGeometry}.kt
    "$core"/media/FontInfo.kt
    "$core"/native/{ElfFile,Arm64Disassembler}.kt
    "$core"/pdf/{PdfCompression,PdfFilters,PdfLexer,PdfObjects,PdfNativeObjects,PdfNativeIndex,PdfFile,PdfWriter,PdfSecurity,PdfPageTree,PdfMerger}.kt
    "$core"/pdf/view/{DocLayout,PdfBidiOrder,PdfSearch,PdfTextLayout,PdfDocument,Pdfium}.kt
    "$core"/docs/{OfficePreview,DocxWriter,SvgPathCodec,JsonTool,JsonNative}.kt
    "$core"/fs/{DuplicateFiles,FileAccess,StagedWrite,TransferQueue,QueueCodec,DropRules,TransferControl,VerifiedCopy,MoveInventory}.kt
    "$core"/compare/{FileCompare,FolderCompare,TextDiffEngine,ArchiveDiffEngine,PanelComparison,ApkInventory}.kt
    "$core"/dex/{DexLogicNative,SmaliFlow,SmaliFlowNative,NativeSmaliMembers,SmaliOutline,SmaliRefs,SmaliText,DexTree,DexOrder,NativeDexIndex}.kt
    "$core"/res/{AxmlDecoder,AxmlLiteralText,NativeArscIndex,NativeTranslationPlan}.kt
    "$core"/sys/BootImage.kt
    "$core"/text/{TextEncoding,TextPager,TextLiteral,TextBatch}.kt
    "$core"/apk/{Il2CppMetadata,SplitBundle,NativeSplitBundle,JksRecords}.kt
    "$core"/archive/PayloadBin.kt
    "$core"/archive/{ArchiveModels,NativeArchiveTree,NativeZipEdit,ArchiveVolumes,NativeArchiveVolumes}.kt
    "$core"/download/{DownloadJournal,ResumePolicy,NativeDownload,PublicationIntegrity}.kt
    "$core"/remote/{NativeDavListing,RemoteModel,RemoteStreamPump,NativeRemoteInventory,RemoteMoveInventory,RemoteTransfers,RemoteSessions,RemoteUri}.kt
    "$core"/sync/{SyncPlanner,SyncModels,NativeSyncSnapshot,SyncStateStore,FolderSyncEngine}.kt
    "$core"/vault/{NativeVaultLogic,VaultModel,VaultCipher,NativeVaultStream,NativeVaultIndex,VaultIndexPublication,VaultStore}.kt
    "$core"/crypto/FileCipher.kt
)
python3 - "$work/R.kt" "${sources[@]}" "$core/fs/FileOperations.kt" "$core/hex/ByteSource.kt" "$core/remote/RemoteFileSystem.kt" <<'PY'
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
object BuildConfig { const val NATIVE_DUPLICATES = true; const val NATIVE_COMPARE = true; const val NATIVE_TOOLING = true; const val NATIVE_IMAGE = true; const val NATIVE_RENAME = true; const val NATIVE_COPY = true; const val NATIVE_MOVE = true; const val NATIVE_QUEUE = true; const val NATIVE_SYNC = true; const val NATIVE_REMOTE = true }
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
out.write_text("package ir.solina.files.core.fs\n"+s[a:s.index("data class LinkRequest", b)])
PYMODEL
# Pull Android-independent declarations from the actual source, not a
# substitute splitter, HEX editor, naming algorithm or filesystem.
python3 - "$work" "$core" <<'PYHOST'
from pathlib import Path
import sys
out, core = map(Path, sys.argv[1:])
arsc=(core/"res/ArscDocument.kt").read_text()
(out/"ArscResource.kt").write_text("package ir.solina.files.core.res\nimport java.util.Locale\n"+arsc[arsc.index("data class ArscValue"):arsc.index("class ArscDocument")])
dex=(core/"dex/DexTools.kt").read_text()
(out/"DexClass.kt").write_text("package ir.solina.files.core.dex\n"+dex[dex.index("data class DexClass"):dex.index("object DexTools")])
(out/"DexDanglingRef.kt").write_text("package ir.solina.files.core.dex\n"+next(line for line in (core/"dex/DexBatch.kt").read_text().splitlines() if line.startswith("data class DexDanglingRef(")))
import re
limit = re.search(r"const val MAX_TOTAL = [^\n]+", (core / "archive/ArchiveWalk.kt").read_text()).group(0)
(out/"ArchiveWalk.kt").write_text("package ir.solina.files.core.archive\nobject ArchiveWalk { " + limit + " }\n")
s = (core / "fs/FileOperations.kt").read_text()
a=s.index("    fun validateName(")
b=s.index("    suspend fun mkdir(", a)
(out/"ValidateName.kt").write_text("package ir.solina.files.core.fs\nimport ir.solina.files.R\nimport ir.solina.files.core.i18n.tr\nobject FileOperations {\n" + s[a:b] + "}\n")
s = (core / "hex/ByteSource.kt").read_text()
(out/"ByteSource.kt").write_text(s[:s.index("object ByteSources {")].replace("import ir.solina.files.core.root.RootManager\n", ""))
s = (core / "model/Sort.kt").read_text()
(out/"Sort.kt").write_text("package ir.solina.files.core.model\n" + s[s.index("enum class SortBy"):s.index("object FolderSorts")])
# The adapter factory links Android and the protocol clients; the real
# interface and default transfer contract are independent of them.
s=(core/"remote/RemoteFileSystem.kt").read_text()
(out/"RemoteFileSystem.kt").write_text(s[:s.index("object RemoteFileSystems")].replace("import ir.solina.files.core.vault.Vault\n","").replace("import ir.solina.files.core.vault.VaultFileSystem\n","") +
    "object RemoteFileSystems { fun create(connection: RemoteConnection): RemoteFileSystem = error(\"Inject a host test adapter\") }\n")
# Use the actual pure helpers for the end-to-end remote transfer tests.
s=(core/"fs/FsUtil.kt").read_text()
fs_stub=out/"FsUtil.kt"
fs_stub.write_text(fs_stub.read_text().rstrip().removesuffix("}") + s[s.index("    fun deleteRecursively("):s.index("    fun copyTree(")] + "}\n")
PYHOST
cat > "$work/Build.kt" <<'KT'
package android.os
object Build {
    object VERSION { const val SDK_INT = 37 }
    object VERSION_CODES { const val O = 26 }
}
KT
cat > "$work/Serializable.kt" <<'KT'
package kotlinx.serialization
annotation class Serializable
fun <T> kotlinx.serialization.json.Json.encodeToString(value: T): String = error("Serialization runtime not installed")
KT
# Store tests inject a real data key and encrypted v1 index. Password/key
# serialization and apksig manifest interpretation are Android-only here;
# fail loudly if any host test accidentally invokes these compile-only stubs.
cat > "$work/ArchiveReader.kt" <<'KT'
package ir.solina.files.core.archive
object ArchiveReader { fun isZip(path: String): Boolean = error("Unused host stub: $path") }
KT
cat > "$work/Json.kt" <<'KT'
package kotlinx.serialization.json
class Json(configure: Config.() -> Unit) {
    class Config { var ignoreUnknownKeys = false }
    init { Config().configure() }
    inline fun <reified T> decodeFromString(value: String): T = error("Serialization runtime not installed")
}
KT
cat > "$work/ApkUtils.kt" <<'KT'
package com.android.apksig.apk
import java.nio.ByteBuffer
object ApkUtils {
    const val ANDROID_MANIFEST_ZIP_ENTRY_NAME = "AndroidManifest.xml"
    fun getPackageNameFromBinaryAndroidManifest(b: ByteBuffer): String = error("Android-only")
    fun getLongVersionCodeFromBinaryAndroidManifest(b: ByteBuffer): Long = error("Android-only")
    fun getMinSdkVersionFromBinaryAndroidManifest(b: ByteBuffer): Int = error("Android-only")
}
KT
cat > "$work/StringRes.kt" <<'KT'
package androidx.annotation
annotation class StringRes
KT
java -cp "$KOTLIN_CLASSPATH" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -classpath "$KOTLIN_CLASSPATH" -d "$work/tooling.jar" \
  "$work/"*.kt "${sources[@]}" \
  "$root/app/src/test/java/ir/solina/files/core/fs/StagedWriteTest.kt" \
  "$root/app/src/test/java/ir/solina/files/core/nativebridge/NativeToolingTest.kt" \
  "$root/app/src/test/java/ir/solina/files/core/nativebridge/NativeTransferBatchTest.kt" \
  "$root/app/src/test/java/ir/solina/files/core/nativebridge/NativeArchiveDexResourceTest.kt" \
  "$root/app/src/test/java/ir/solina/files/core/nativebridge/NativeInventoryVolumeTest.kt" \
  "$root/app/src/test/java/ir/solina/files/core/nativebridge/NativeVaultBundleTest.kt" \
  "$root/app/src/test/java/ir/solina/files/core/nativebridge/NativeSpecialistTest.kt" \
  "$root/app/src/test/java/ir/solina/files/core/nativebridge/NativeBulkTest.kt" \
  "$root/app/src/androidTest/java/ir/solina/files/core/sync/FolderSyncTest.kt"
java -Xmx512m -Dsolina.requireNative=true -Djava.library.path="$(dirname "$lib")" \
  -cp "$work/tooling.jar:$KOTLIN_CLASSPATH" org.junit.runner.JUnitCore \
  ir.solina.files.core.fs.StagedWriteTest \
  ir.solina.files.core.nativebridge.NativeToolingTest \
  ir.solina.files.core.nativebridge.NativeTransferBatchTest \
  ir.solina.files.core.nativebridge.NativeArchiveDexResourceTest \
  ir.solina.files.core.nativebridge.NativeInventoryVolumeTest \
  ir.solina.files.core.nativebridge.NativeVaultBundleTest \
  ir.solina.files.core.nativebridge.NativeSpecialistTest \
  ir.solina.files.core.nativebridge.NativeBulkTest \
  ir.solina.files.core.sync.FolderSyncTest
