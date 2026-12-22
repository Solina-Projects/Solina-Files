package ir.solina.files.core.nativebridge

internal interface ArchiveSink {
    fun begin(name: String, size: Long, packed: Long, time: Long, flags: Int): Boolean
    fun write(data: ByteArray, length: Int)
    fun checkpoint() {}
    fun finish()
}
