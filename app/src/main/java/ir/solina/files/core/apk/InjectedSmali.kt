package ir.solina.files.core.apk

// Batch B2 — smali sources of the two tiny helper classes the patch
// tools inject into an APK. Both are plain Java-level code written as
// smali text so no extra build step is needed on-device:
//
//   Decryptor — XOR + hex string decryptor used by string encryption.
//     The key byte is baked into the xor-int/lit8 instruction, so every
//     obfuscated APK gets its own key.
//   CrashLog (+ CrashLog$Handler) — installs a default uncaught
//     exception handler that appends the stack trace to
//     getExternalFilesDir()/crash.log and then forwards to the previous
//     handler (or kills the process when there is none).
object InjectedSmali {

    fun decryptorSmali(type: String, keyByte: Int): String {
        val keyHex = "0x" + keyByte.toString(16).uppercase().padStart(2, '0')
        return DECRYPTOR_TEMPLATE.replace("%TYPE%", type).replace("%KEY%", keyHex)
    }

    fun crashLogSmali(type: String, handlerType: String): Map<String, String> = mapOf(
        type to CRASH_LOG_TEMPLATE.replace("%TYPE%", type).replace("%HANDLER%", handlerType),
        handlerType to CRASH_HANDLER_TEMPLATE.replace("%TYPE%", type).replace("%HANDLER%", handlerType),
    )

    private const val DECRYPTOR_TEMPLATE = """.class public final %TYPE%
.super Ljava/lang/Object;
.source "Decryptor.java"

.method public constructor <init>()V
    .locals 0
    invoke-direct {p0}, Ljava/lang/Object;-><init>()V
    return-void
.end method

.method public static d(Ljava/lang/String;)Ljava/lang/String;
    .locals 4
    invoke-static {p0}, %TYPE%->h(Ljava/lang/String;)[B
    move-result-object v0
    const/4 v1, 0x0
    :b2_loop
    array-length v2, v0
    if-ge v1, v2, :b2_done
    aget-byte v3, v0, v1
    xor-int/lit8 v3, v3, %KEY%
    int-to-byte v3, v3
    aput-byte v3, v0, v1
    add-int/lit8 v1, v1, 0x1
    goto :b2_loop
    :b2_done
    new-instance v1, Ljava/lang/String;
    const-string v2, "UTF-8"
    invoke-direct {v1, v0, v2}, Ljava/lang/String;-><init>([BLjava/lang/String;)V
    return-object v1
.end method

.method private static h(Ljava/lang/String;)[B
    .locals 6
    invoke-virtual {p0}, Ljava/lang/String;->length()I
    move-result v0
    div-int/lit8 v0, v0, 0x2
    new-array v1, v0, [B
    const/4 v2, 0x0
    :b2_h_loop
    if-ge v2, v0, :b2_h_done
    mul-int/lit8 v3, v2, 0x2
    invoke-virtual {p0, v3}, Ljava/lang/String;->charAt(I)C
    move-result v3
    const/16 v4, 0x10
    invoke-static {v3, v4}, Ljava/lang/Character;->digit(CI)I
    move-result v3
    shl-int/lit8 v3, v3, 0x4
    mul-int/lit8 v4, v2, 0x2
    add-int/lit8 v4, v4, 0x1
    invoke-virtual {p0, v4}, Ljava/lang/String;->charAt(I)C
    move-result v4
    const/16 v5, 0x10
    invoke-static {v4, v5}, Ljava/lang/Character;->digit(CI)I
    move-result v4
    add-int v3, v3, v4
    int-to-byte v3, v3
    aput-byte v3, v1, v2
    add-int/lit8 v2, v2, 0x1
    goto :b2_h_loop
    :b2_h_done
    return-object v1
.end method
"""

    private const val CRASH_LOG_TEMPLATE = """.class public final %TYPE%
.super Ljava/lang/Object;
.source "CrashLog.java"

.field private static armed:Z

.method public constructor <init>()V
    .locals 0
    invoke-direct {p0}, Ljava/lang/Object;-><init>()V
    return-void
.end method

.method public static init(Landroid/content/Context;)V
    .locals 2
    sget-boolean v0, %TYPE%->armed:Z
    if-nez v0, :b2_done
    const/4 v0, 0x1
    sput-boolean v0, %TYPE%->armed:Z
    invoke-static {}, Ljava/lang/Thread;->getDefaultUncaughtExceptionHandler()Ljava/lang/Thread${'$'}UncaughtExceptionHandler;
    move-result-object v0
    new-instance v1, %HANDLER%
    invoke-direct {v1, p0, v0}, %HANDLER%-><init>(Landroid/content/Context;Ljava/lang/Thread${'$'}UncaughtExceptionHandler;)V
    invoke-static {v1}, Ljava/lang/Thread;->setDefaultUncaughtExceptionHandler(Ljava/lang/Thread${'$'}UncaughtExceptionHandler;)V
    :b2_done
    return-void
.end method
"""

    private const val CRASH_HANDLER_TEMPLATE = """.class final %HANDLER%
.super Ljava/lang/Object;
.source "CrashLog.java"
.implements Ljava/lang/Thread${'$'}UncaughtExceptionHandler;

.field private final ctx:Landroid/content/Context;
.field private final prev:Ljava/lang/Thread${'$'}UncaughtExceptionHandler;

.method public constructor <init>(Landroid/content/Context;Ljava/lang/Thread${'$'}UncaughtExceptionHandler;)V
    .locals 0
    invoke-direct {p0}, Ljava/lang/Object;-><init>()V
    iput-object p1, p0, %HANDLER%->ctx:Landroid/content/Context;
    iput-object p2, p0, %HANDLER%->prev:Ljava/lang/Thread${'$'}UncaughtExceptionHandler;
    return-void
.end method

.method public uncaughtException(Ljava/lang/Thread;Ljava/lang/Throwable;)V
    .locals 5
    :b2_try
    new-instance v0, Ljava/io/StringWriter;
    invoke-direct {v0}, Ljava/io/StringWriter;-><init>()V
    new-instance v1, Ljava/io/PrintWriter;
    invoke-direct {v1, v0}, Ljava/io/PrintWriter;-><init>(Ljava/io/Writer;)V
    invoke-virtual {p2, v1}, Ljava/lang/Throwable;->printStackTrace(Ljava/io/PrintWriter;)V
    invoke-virtual {v1}, Ljava/io/PrintWriter;->flush()V
    invoke-virtual {v0}, Ljava/io/StringWriter;->toString()Ljava/lang/String;
    move-result-object v0
    iget-object v1, p0, %HANDLER%->ctx:Landroid/content/Context;
    const/4 v2, 0x0
    invoke-virtual {v1, v2}, Landroid/content/Context;->getExternalFilesDir(Ljava/lang/String;)Ljava/io/File;
    move-result-object v1
    if-eqz v1, :b2_after
    new-instance v2, Ljava/io/File;
    const-string v3, "crash.log"
    invoke-direct {v2, v1, v3}, Ljava/io/File;-><init>(Ljava/io/File;Ljava/lang/String;)V
    new-instance v3, Ljava/io/FileWriter;
    const/4 v4, 0x1
    invoke-direct {v3, v2, v4}, Ljava/io/FileWriter;-><init>(Ljava/io/File;Z)V
    invoke-virtual {v3, v0}, Ljava/io/FileWriter;->write(Ljava/lang/String;)V
    invoke-virtual {v3}, Ljava/io/FileWriter;->close()V
    :b2_after
    iget-object v0, p0, %HANDLER%->prev:Ljava/lang/Thread${'$'}UncaughtExceptionHandler;
    if-eqz v0, :b2_kill
    invoke-interface {v0, p1, p2}, Ljava/lang/Thread${'$'}UncaughtExceptionHandler;->uncaughtException(Ljava/lang/Thread;Ljava/lang/Throwable;)V
    return-void
    :b2_kill
    invoke-static {}, Landroid/os/Process;->myPid()I
    move-result v0
    invoke-static {v0}, Landroid/os/Process;->killProcess(I)V
    return-void
    :b2_catch
    move-exception v0
    goto :b2_after
    .catch Ljava/lang/Throwable; {:b2_try .. :b2_after} :b2_catch
.end method
"""
}
