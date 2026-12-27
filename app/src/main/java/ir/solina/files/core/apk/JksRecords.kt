package ir.solina.files.core.apk

import ir.solina.files.BuildConfig
import ir.solina.files.core.nativebridge.NativeBridge
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.TreeSet

/** JKS envelope only. No private-key decryption or ASN.1 parsing here. */
internal object JksRecords {
    const val MAX_BYTES = 32 * 1024 * 1024
    private const val MAX_ENTRIES = 10_000
    private const val MAX_KEY = 8 * 1024 * 1024
    private const val MAX_CERT = 4 * 1024 * 1024
    private const val MAX_CHAIN = 256
    private const val MAX_CERTS = 100_000
    private const val MAGIC = 0xFEEDFEED.toInt()
    private const val DIGEST = 20
    private val whitener = "Mighty Aphrodite".toByteArray(Charsets.UTF_8)
    data class Span(val start: Int,val end: Int) { val size get()=end-start }
    data class Record(val alias: String,val created: Long,val key: Span?,val certificates: List<Span>)
    data class Index(val bodyEnd: Int,val records: List<Record>)

    private fun header(bytes: ByteArray): Triple<Int,Int,Int> {
        require(bytes.size in 32..MAX_BYTES)
        val b=ByteBuffer.wrap(bytes)
        require(b.int==MAGIC)
        val version=b.int;require(version in 1..2)
        val size=b.int;val end=bytes.size-DIGEST
        require(size in 0..MAX_ENTRIES && size<=(end-12)/14)
        return Triple(version,size,end)
    }

    private fun utf(bytes: ByteArray,span: Span): String {
        require(span.size in 2..65537)
        return DataInputStream(ByteArrayInputStream(bytes,span.start,span.size)).use {
            val text=it.readUTF();require(it.read()==-1);text
        }
    }

    /** Source spans strictly ordered and bounded before decoding aliases/certs. */
    fun native(bytes: ByteArray,enabled: Boolean = BuildConfig.NATIVE_TOOLING): Index? {
        if (!enabled) return null
        return runCatching {
            val (_,size,end)=header(bytes)
            val packet=NativeBridge.tryToolBytes(58,bytes) ?: return null
            DataInputStream(ByteArrayInputStream(packet)).use { input ->
                require(input.readInt()==end && input.readInt()==size)
                var last=12;var certBudget=MAX_CERTS
                fun span(max: Int,optional: Boolean=false): Span? {
                    val a=input.readInt();val z=input.readInt()
                    if (optional && a==0 && z==0) return null
                    require(a in last..end && z in a+1..end && z-a<=max)
                    last=z;return Span(a,z)
                }
                val aliases=TreeSet(String.CASE_INSENSITIVE_ORDER)
                val records=List(size) {
                    val a=span(65537)!!
                    val alias=utf(bytes,a);require(aliases.add(alias))
                    val created=input.readLong()
                    val key=span(MAX_KEY,true)
                    val count=input.readInt()
                    require(count in 0..MAX_CHAIN && count<=certBudget && (key!=null || count==1))
                    certBudget-=count
                    Record(alias,created,key,List(count) { span(MAX_CERT)!! })
                }
                require(input.read()==-1)
                Index(end,records)
            }
        }.getOrNull()
    }

    fun jvm(bytes: ByteArray): Index {
        val (version,size,end)=header(bytes)
        val b=ByteBuffer.wrap(bytes,0,end)
        b.position(12)
        fun utf(): String {
            val start=b.position(); val n=b.short.toInt() and 65535
            require(n<=b.remaining());b.position(b.position()+n)
            return utf(bytes,Span(start,b.position()))
        }
        fun blob(max: Int): Span {
            val n=b.int;require(n in 1..max && n<=b.remaining())
            val start=b.position();b.position(start+n);return Span(start,b.position())
        }
        fun cert(): Span {
            if (version==2) {
                val kind=utf()
                require(kind.equals("X.509",true) || kind.equals("X509",true))
            }
            return blob(MAX_CERT)
        }
        var budget=MAX_CERTS
        val aliases=TreeSet(String.CASE_INSENSITIVE_ORDER)
        val records=List(size) {
            val tag=b.int;require(tag in 1..2)
            val alias=utf();require(aliases.add(alias))
            val created=b.long
            val key=if (tag==1) blob(MAX_KEY) else null
            val count=if (tag==1) b.int else 1
            require(count in 0..MAX_CHAIN && count<=budget)
            budget-=count
            Record(alias,created,key,List(count) { cert() })
        }
        require(!b.hasRemaining())
        return Index(end,records)
    }

    fun read(bytes: ByteArray): Index = native(bytes) ?: jvm(bytes)

    /** JKS legacy SHA-1 integrity, not a modern password-hardening KDF. */
    fun verify(bytes: ByteArray,password: CharArray,index: Index): Boolean {
        require(index.bodyEnd==bytes.size-DIGEST)
        val pass=ByteArray(password.size*2)
        for (i in password.indices) {
            pass[i*2]=(password[i].code ushr 8).toByte();pass[i*2+1]=password[i].code.toByte()
        }
        val expected=bytes.copyOfRange(index.bodyEnd,bytes.size)
        val actual=try {
            MessageDigest.getInstance("SHA-1").run {
                update(pass);update(whitener);update(bytes,0,index.bodyEnd);digest()
            }
        } finally { pass.fill(0) }
        return try { MessageDigest.isEqual(expected,actual) }
        finally { actual.fill(0);expected.fill(0) }
    }
}
