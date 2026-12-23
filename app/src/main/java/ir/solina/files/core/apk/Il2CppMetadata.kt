package ir.solina.files.core.apk

import java.io.IOException
import java.nio.ByteBuffer
import ir.solina.files.core.nativebridge.NativeTooling

/**
 * Reader for Unity IL2CPP `global-metadata.dat`, following the layout used by
 * Il2CppDumper (Perfare/Il2CppDumper): header of (offset, size) section pairs,
 * then the definition tables. Supported integer metadata versions: 24 (with the
 * 24.1 sub-layout, detected the same way Il2CppDumper does it: image tokens
 * other than 1), 27, 28 and 29.
 *
 * Later versions (31: extra return-parameter token; 39: count triples) and the
 * rare 24.2 / 24.4 sub-layouts are refused with a clear error instead of being
 * mis-parsed. Type names come from the metadata alone: a type index is
 * resolved through the owning type definition's byval index, so generic
 * instantiations, arrays and pointers (which only exist inside libil2cpp.so)
 * are reported as `type#N`.
 */
class Il2CppMetadataException(message: String) : IOException(message)

data class Il2CppParameterInfo(val name: String, val type: String)

data class Il2CppMethodInfo(
    val name: String,
    val returnType: String,
    val parameters: List<Il2CppParameterInfo>,
    val access: String,
    val isStatic: Boolean,
    val isVirtual: Boolean,
    val isAbstract: Boolean,
)

data class Il2CppFieldInfo(
    val name: String,
    val type: String,
    val defaultValue: String?,
)

data class Il2CppPropertyInfo(
    val name: String,
    val type: String,
    val getter: String?,
    val setter: String?,
)

data class Il2CppEventInfo(
    val name: String,
    val type: String,
    val adder: String?,
    val remover: String?,
    val raiser: String?,
)

data class Il2CppTypeInfo(
    val index: Int,
    val namespace: String,
    val name: String,
    val qualifiedName: String,
    val kind: String,
    val access: String,
    val isAbstract: Boolean,
    val isSealed: Boolean,
    val parent: String?,
    val interfaces: List<String>,
    val methods: List<Il2CppMethodInfo>,
    val fields: List<Il2CppFieldInfo>,
    val properties: List<Il2CppPropertyInfo>,
    val events: List<Il2CppEventInfo>,
)

data class Il2CppImageInfo(
    val name: String,
    val assembly: String,
    val types: List<Il2CppTypeInfo>,
)

data class Il2CppMetadata(
    val version: String,
    val images: List<Il2CppImageInfo>,
    val typeCount: Int,
    val methodCount: Int,
    val fieldCount: Int,
    val stringLiteralCount: Int,
)

class Il2CppMetadataParser private constructor(private val bytes: ByteArray, private val native: Boolean) {

    private val stringCache = HashMap<Int, String>()

    private data class Section(val offset: Int, val size: Int)

    private class RawTypeDef(
        val nameIndex: Int,
        val namespaceIndex: Int,
        val byvalTypeIndex: Int,
        val declaringTypeIndex: Int,
        val parentIndex: Int,
        val elementTypeIndex: Int,
        val genericContainerIndex: Int,
        val flags: Int,
        val fieldStart: Int,
        val methodStart: Int,
        val eventStart: Int,
        val propertyStart: Int,
        val nestedTypesStart: Int,
        val interfacesStart: Int,
        val methodCount: Int,
        val propertyCount: Int,
        val fieldCount: Int,
        val eventCount: Int,
        val nestedTypeCount: Int,
        val interfacesCount: Int,
        val bitfield: Int,
    )

    private class RawMethodDef(
        val nameIndex: Int,
        val declaringType: Int,
        val returnType: Int,
        val parameterStart: Int,
        val flags: Int,
        val parameterCount: Int,
    )

    private class RawFieldDef(val nameIndex: Int, val typeIndex: Int)
    private class RawParameterDef(val nameIndex: Int, val typeIndex: Int)
    private class RawPropertyDef(val nameIndex: Int, val get: Int, val set: Int, val attrs: Int)
    private class RawEventDef(val nameIndex: Int, val typeIndex: Int, val add: Int, val remove: Int, val raise: Int)
    private class RawImageDef(val nameIndex: Int, val assemblyIndex: Int, val typeStart: Int, val typeCount: Int, val token: Int)
    private class RawAssemblyDef(val nameIndex: Int)
    private class RawGenericContainer(val typeArgc: Int, val genericParameterStart: Int)
    private class RawGenericParameter(val nameIndex: Int)
    private class RawStringLiteral(val length: Int, val dataIndex: Int)
    private class RawDefaultValue(val targetIndex: Int, val typeIndex: Int, val dataIndex: Int)

    private fun u32(off: Int): Int =
        (bytes[off].toInt() and 0xFF) or
            ((bytes[off + 1].toInt() and 0xFF) shl 8) or
            ((bytes[off + 2].toInt() and 0xFF) shl 16) or
            ((bytes[off + 3].toInt() and 0xFF) shl 24)

    private fun i32(off: Int): Int = u32(off)

    private fun u16(off: Int): Int =
        (bytes[off].toInt() and 0xFF) or ((bytes[off + 1].toInt() and 0xFF) shl 8)

    private fun checkRange(offset: Int, size: Int, what: String) {
        if (offset < 0 || size < 0 || offset.toLong() + size.toLong() > bytes.size.toLong()) {
            throw Il2CppMetadataException("Section $what is outside the file (offset=$offset size=$size file=${bytes.size})")
        }
    }

    private fun checkCount(size: Int, recordSize: Int, what: String): Int {
        if (recordSize <= 0 || size % recordSize != 0) {
            throw Il2CppMetadataException("Section $what has size $size, not a multiple of record size $recordSize (unsupported sub-version?)")
        }
        return size / recordSize
    }

    private fun stringAt(index: Int): String {
        stringCache[index]?.let { return it }
        if (index < 0 || index >= stringSize) return ""
        val start = stringOffset + index
        var end = start
        while (end < stringOffset + stringSize && bytes[end] != 0.toByte()) end++
        val value = String(bytes, start, end - start, Charsets.UTF_8)
        stringCache[index] = value
        return value
    }

    private var stringOffset: Int = 0
    private var stringSize: Int = 0
    private var defaultValueDataOffset: Int = 0

    private lateinit var typeDefs: List<RawTypeDef>
    private lateinit var methodDefs: List<RawMethodDef>
    private lateinit var fieldDefs: List<RawFieldDef>
    private lateinit var parameterDefs: List<RawParameterDef>
    private lateinit var propertyDefs: List<RawPropertyDef>
    private lateinit var eventDefs: List<RawEventDef>
    private lateinit var genericContainers: List<RawGenericContainer>
    private lateinit var genericParameters: List<RawGenericParameter>
    private lateinit var interfaceIndices: IntArray
    private lateinit var nestedTypeIndices: IntArray
    private lateinit var fieldDefaults: Map<Int, RawDefaultValue>

    private val byvalToDef = HashMap<Int, Int>()

    fun parse(): Il2CppMetadata {
        if (bytes.size < 8) throw Il2CppMetadataException("File too small for IL2CPP metadata (${bytes.size} bytes)")
        val sanity = u32(0)
        if (sanity != 0xFAB11BAF.toInt()) {
            throw Il2CppMetadataException("Bad magic: expected 0xFAB11BAF, found 0x${sanity.toUInt().toString(16)}")
        }
        val versionInt = i32(4)
        if (versionInt !in listOf(24, 27, 28, 29)) {
            throw Il2CppMetadataException("Unsupported metadata version: $versionInt (supported: 24, 27, 28, 29)")
        }

        // Header: (offset, size) pairs in Il2CppDumper order. Fields that only
        // exist for some versions are skipped when reading (the cursor below).
        var pos = 8
        fun section(): Section {
            if (pos > bytes.size - 8) throw Il2CppMetadataException("Truncated metadata header")
            val s = Section(u32(pos), i32(pos + 4))
            pos += 8
            return s
        }
        fun skipSection() {
            pos += 8
        }

        val stringLiteral = section()
        val stringLiteralData = section()
        val stringSection = section()
        val events = section()
        val properties = section()
        val methods = section()
        val parameterDefaultValues = section()
        val fieldDefaultValues = section()
        val defaultValueData = section()
        val fieldMarshaledSizes = section()
        val parameters = section()
        val fields = section()
        val genericParametersSection = section()
        val genericParameterConstraints = section()
        val genericContainersSection = section()
        val nestedTypes = section()
        val interfaces = section()
        val vtableMethods = section()
        val interfaceOffsets = section()
        val typeDefinitions = section()
        if (versionInt == 24) {
            skipSection() // rgctxEntries (offset, count), v24.0/24.1 only
            skipSection()
        }
        val images = section()
        val assemblies = section()
        if (versionInt == 24) {
            skipSection() // metadataUsageLists
            skipSection() // metadataUsagePairs
        }
        val fieldRefs = section()
        val referencedAssemblies = section()
        if (versionInt == 24 || versionInt == 27) {
            skipSection() // attributesInfo (offset, count)
            skipSection() // attributeTypes (offset, count)
        }
        if (versionInt == 29) {
            skipSection() // attributeData
            skipSection() // attributeDataRange
        }
        val unresolvedTypes = section()
        val unresolvedRanges = section()
        val windowsRuntimeTypeNames = section()
        if (versionInt >= 27) skipSection() // windowsRuntimeStrings
        val exportedTypeDefinitions = section()
        // Validate the ranges we keep.
        listOf(
            stringLiteral, stringLiteralData, stringSection, events, properties, methods,
            parameterDefaultValues, fieldDefaultValues, defaultValueData, fieldMarshaledSizes,
            parameters, fields, genericParametersSection, genericParameterConstraints,
            genericContainersSection, nestedTypes, interfaces, vtableMethods, interfaceOffsets,
            typeDefinitions, images, assemblies, fieldRefs, referencedAssemblies,
            unresolvedTypes, unresolvedRanges, windowsRuntimeTypeNames, exportedTypeDefinitions,
        ).forEach { checkRange(it.offset, it.size, "header") }

        stringOffset = stringSection.offset
        stringSize = stringSection.size
        defaultValueDataOffset = defaultValueData.offset

        // Images first: the v24.1 sub-layout is detected from image tokens,
        // exactly like Il2CppDumper (v24 image tokens are always 1).
        var version = versionInt.toString()
        var imageRecordSize = if (versionInt == 24) 32 else 40
        var assemblyRecordSize = if (versionInt == 24) 68 else 64
        var typeRecordSize = if (versionInt == 24) 104 else 88
        var methodRecordSize = if (versionInt == 24) 56 else 36
        var parameterRecordSize = if (versionInt == 24) 16 else 12
        var fieldRecordSize = if (versionInt == 24) 16 else 12
        var propertyRecordSize = if (versionInt == 24) 24 else 20
        var eventRecordSize = if (versionInt == 24) 28 else 24
        if (versionInt == 24) {
            val guessCount = images.size / 32
            val rawImages = readImages(images.offset, guessCount, 32)
            if (rawImages.any { it.token != 1 }) {
                version = "24.1"
                imageRecordSize = 40
                typeRecordSize = 96
                methodRecordSize = 52
                parameterRecordSize = 12
                fieldRecordSize = 12
                propertyRecordSize = 20
                eventRecordSize = 24
            }
        }

        val imageCount = checkCount(images.size, imageRecordSize, "images")
        val rawImages = readImages(images.offset, imageCount, imageRecordSize)
        val assemblyCount = checkCount(assemblies.size, assemblyRecordSize, "assemblies")
        val rawAssemblies = readAssemblies(assemblies.offset, assemblyCount, assemblyRecordSize, version)
        val typeCount = checkCount(typeDefinitions.size, typeRecordSize, "typeDefinitions")
        typeDefs = readTypeDefs(typeDefinitions.offset, typeCount, typeRecordSize, version)
        val methodCount = checkCount(methods.size, methodRecordSize, "methods")
        methodDefs = readMethodDefs(methods.offset, methodCount, methodRecordSize, version)
        val parameterCount = checkCount(parameters.size, parameterRecordSize, "parameters")
        parameterDefs = readParameters(parameters.offset, parameterCount, parameterRecordSize, version)
        val fieldCount = checkCount(fields.size, fieldRecordSize, "fields")
        fieldDefs = readFields(fields.offset, fieldCount, fieldRecordSize, version)
        val propertyCount = checkCount(properties.size, propertyRecordSize, "properties")
        propertyDefs = readProperties(properties.offset, propertyCount, propertyRecordSize, version)
        val eventCount = checkCount(events.size, eventRecordSize, "events")
        eventDefs = readEvents(events.offset, eventCount, eventRecordSize, version)
        val genericContainerCount = checkCount(genericContainersSection.size, 16, "genericContainers")
        genericContainers = readGenericContainers(genericContainersSection.offset, genericContainerCount)
        val genericParameterCount = checkCount(genericParametersSection.size, 16, "genericParameters")
        genericParameters = readGenericParameters(genericParametersSection.offset, genericParameterCount)
        val stringLiteralCount = checkCount(stringLiteral.size, 8, "stringLiterals")
        val stringLiterals = readStringLiterals(stringLiteral.offset, stringLiteralCount)
        val fieldDefaultCount = checkCount(fieldDefaultValues.size, 12, "fieldDefaultValues")
        fieldDefaults = readDefaultValues(fieldDefaultValues.offset, fieldDefaultCount).associateBy { it.targetIndex }
        val parameterDefaultCount = checkCount(parameterDefaultValues.size, 12, "parameterDefaultValues")
        readDefaultValues(parameterDefaultValues.offset, parameterDefaultCount) // parsed for validation only

        interfaceIndices = readIntArray(interfaces.offset, interfaces.size / 4)
        nestedTypeIndices = readIntArray(nestedTypes.offset, nestedTypes.size / 4)

        typeDefs.forEachIndexed { idx, def -> byvalToDef.putIfAbsent(def.byvalTypeIndex, idx) }

        val imagesOut = rawImages.map { image ->
            val assemblyName = rawAssemblies.getOrNull(image.assemblyIndex)?.let { stringAt(it.nameIndex) }.orEmpty()
            val types = (image.typeStart.coerceIn(0, typeDefs.size) until
                (image.typeStart.toLong() + image.typeCount.toLong()).coerceIn(0, typeDefs.size.toLong()).toInt())
                .map(::buildType)
            Il2CppImageInfo(name = stringAt(image.nameIndex), assembly = assemblyName, types = types)
        }
        return Il2CppMetadata(
            version = version,
            images = imagesOut,
            typeCount = typeDefs.size,
            methodCount = methodDefs.size,
            fieldCount = fieldDefs.size,
            stringLiteralCount = stringLiterals.size,
        )
    }

    /** Decode packed table rows in native code; do not copy the full metadata for every table. */
    private fun <T> nativeRows(
        offset: Int, count: Int, stride: Int, kind: Int, version: String, columns: Int,
        decode: (ByteBuffer) -> T,
    ): List<T>? {
        if (!native || !NativeTooling.enabled || count == 0) return null
        val size = count.toLong() * stride
        if (size > 32L * 1024 * 1024 || count > 500_000 || offset < 0 || size > bytes.size.toLong() - offset) return null
        val layout = when (version) { "24" -> 240; "24.1" -> 241; else -> version.toIntOrNull() ?: return null }
        val packet = NativeTooling.bytes(NativeTooling.IL2CPP_ROWS,
            bytes.copyOfRange(offset, offset + size.toInt()), kind, layout) ?: return null
        if (packet.size.toLong() != count.toLong() * columns * 4) return null
        val p = NativeTooling.packet(packet)
        return List(count) { decode(p) }
    }

    private fun readImages(offset: Int, count: Int, recordSize: Int): List<RawImageDef> {
        checkRange(offset, count * recordSize, "images")
        nativeRows(offset, count, recordSize, 1, if (recordSize == 32) "24" else "29", 5) { p ->
            RawImageDef(p.int, p.int, p.int, p.int, p.int)
        }?.let { return it }
        return (0 until count).map { i ->
            val p = offset + i * recordSize
            var q = p
            val nameIndex = u32(q); q += 4
            val assemblyIndex = i32(q); q += 4
            val typeStart = i32(q); q += 4
            val typeCount = u32(q); q += 4
            q += 8 // exportedTypeStart / exportedTypeCount (v24+)
            q += 4 // entryPointIndex
            val token = u32(q); q += 4
            // customAttributeStart / customAttributeCount (v24.1+) skipped
            RawImageDef(nameIndex, assemblyIndex, typeStart, typeCount, token)
        }
    }

    private fun readAssemblies(offset: Int, count: Int, recordSize: Int, version: String): List<RawAssemblyDef> {
        checkRange(offset, count * recordSize, "assemblies")
        nativeRows(offset, count, recordSize, 2, version, 1) { p ->
            RawAssemblyDef(p.int)
        }?.let { return it }
        return (0 until count).map { i ->
            val p = offset + i * recordSize
            var q = p
            q += 4 // imageIndex
            q += 4 // token (v24.1+) or customAttributeIndex (v24)
            q += 8 // referencedAssemblyStart / referencedAssemblyCount
            val nameIndex = u32(q); q += 4
            q += 4 // cultureIndex
            if (version == "24" || version == "24.1") q += 4 // hashValueIndex
            // publicKeyIndex, hash_alg, hash_len, flags, major, minor, build,
            // revision, public_key_token[8] — not needed for the dump.
            RawAssemblyDef(nameIndex)
        }
    }

    private fun readTypeDefs(offset: Int, count: Int, recordSize: Int, version: String): List<RawTypeDef> {
        checkRange(offset, count * recordSize, "typeDefinitions")
        nativeRows(offset, count, recordSize, 3, version, 21) { p ->
            RawTypeDef(p.int, p.int, p.int, p.int, p.int, p.int, p.int, p.int, p.int, p.int, p.int, p.int, p.int, p.int, p.int, p.int, p.int, p.int, p.int, p.int, p.int)
        }?.let { return it }
        return (0 until count).map { i ->
            val p = offset + i * recordSize
            var q = p
            val nameIndex = u32(q); q += 4
            val namespaceIndex = u32(q); q += 4
            if (version == "24") q += 4 // customAttributeIndex
            val byvalTypeIndex = i32(q); q += 4
            if (version == "24" || version == "24.1") q += 4 // byrefTypeIndex
            val declaringTypeIndex = i32(q); q += 4
            val parentIndex = i32(q); q += 4
            val elementTypeIndex = i32(q); q += 4
            if (version == "24" || version == "24.1") q += 8 // rgctxStartIndex / rgctxCount
            val genericContainerIndex = i32(q); q += 4
            val flags = u32(q); q += 4
            val fieldStart = i32(q); q += 4
            val methodStart = i32(q); q += 4
            val eventStart = i32(q); q += 4
            val propertyStart = i32(q); q += 4
            val nestedTypesStart = i32(q); q += 4
            val interfacesStart = i32(q); q += 4
            q += 4 // vtableStart
            q += 4 // interfaceOffsetsStart
            val methodCount = u16(q); q += 2
            val propertyCount = u16(q); q += 2
            val fieldCount = u16(q); q += 2
            val eventCount = u16(q); q += 2
            val nestedTypeCount = u16(q); q += 2
            q += 2 // vtableCount
            val interfacesCount = u16(q); q += 2
            q += 2 // interfaceOffsetsCount
            val bitfield = u32(q); q += 4
            // token skipped
            RawTypeDef(
                nameIndex, namespaceIndex, byvalTypeIndex, declaringTypeIndex, parentIndex,
                elementTypeIndex, genericContainerIndex, flags, fieldStart, methodStart,
                eventStart, propertyStart, nestedTypesStart, interfacesStart, methodCount,
                propertyCount, fieldCount, eventCount, nestedTypeCount, interfacesCount, bitfield,
            )
        }
    }

    private fun readMethodDefs(offset: Int, count: Int, recordSize: Int, version: String): List<RawMethodDef> {
        checkRange(offset, count * recordSize, "methods")
        nativeRows(offset, count, recordSize, 4, version, 6) { p ->
            RawMethodDef(p.int, p.int, p.int, p.int, p.int, p.int)
        }?.let { return it }
        return (0 until count).map { i ->
            val p = offset + i * recordSize
            var q = p
            val nameIndex = u32(q); q += 4
            val declaringType = i32(q); q += 4
            val returnType = i32(q); q += 4
            val parameterStart = i32(q); q += 4
            if (version == "24") q += 4 // customAttributeIndex
            q += 4 // genericContainerIndex
            if (version == "24" || version == "24.1") q += 20 // methodIndex, invokerIndex, delegateWrapperIndex, rgctxStartIndex, rgctxCount
            q += 4 // token
            val flags = u16(q); q += 2
            q += 2 // iflags
            q += 2 // slot
            val parameterCount = u16(q); q += 2
            RawMethodDef(nameIndex, declaringType, returnType, parameterStart, flags, parameterCount)
        }
    }

    private fun readParameters(offset: Int, count: Int, recordSize: Int, version: String): List<RawParameterDef> {
        checkRange(offset, count * recordSize, "parameters")
        nativeRows(offset, count, recordSize, 5, version, 2) { p ->
            RawParameterDef(p.int, p.int)
        }?.let { return it }
        return (0 until count).map { i ->
            val p = offset + i * recordSize
            var q = p
            val nameIndex = u32(q); q += 4
            q += 4 // token
            if (version == "24") q += 4 // customAttributeIndex
            val typeIndex = i32(q); q += 4
            RawParameterDef(nameIndex, typeIndex)
        }
    }

    private fun readFields(offset: Int, count: Int, recordSize: Int, version: String): List<RawFieldDef> {
        checkRange(offset, count * recordSize, "fields")
        nativeRows(offset, count, recordSize, 6, version, 2) { p ->
            RawFieldDef(p.int, p.int)
        }?.let { return it }
        return (0 until count).map { i ->
            val p = offset + i * recordSize
            var q = p
            val nameIndex = u32(q); q += 4
            val typeIndex = i32(q); q += 4
            if (version == "24") q += 4 // customAttributeIndex
            // token skipped
            RawFieldDef(nameIndex, typeIndex)
        }
    }

    private fun readProperties(offset: Int, count: Int, recordSize: Int, version: String): List<RawPropertyDef> {
        checkRange(offset, count * recordSize, "properties")
        nativeRows(offset, count, recordSize, 7, version, 4) { p ->
            RawPropertyDef(p.int, p.int, p.int, p.int)
        }?.let { return it }
        return (0 until count).map { i ->
            val p = offset + i * recordSize
            var q = p
            val nameIndex = u32(q); q += 4
            val get = i32(q); q += 4
            val set = i32(q); q += 4
            val attrs = u32(q); q += 4
            if (version == "24") q += 4 // customAttributeIndex
            // token skipped
            RawPropertyDef(nameIndex, get, set, attrs)
        }
    }

    private fun readEvents(offset: Int, count: Int, recordSize: Int, version: String): List<RawEventDef> {
        checkRange(offset, count * recordSize, "events")
        nativeRows(offset, count, recordSize, 8, version, 5) { p ->
            RawEventDef(p.int, p.int, p.int, p.int, p.int)
        }?.let { return it }
        return (0 until count).map { i ->
            val p = offset + i * recordSize
            var q = p
            val nameIndex = u32(q); q += 4
            val typeIndex = i32(q); q += 4
            val add = i32(q); q += 4
            val remove = i32(q); q += 4
            val raise = i32(q); q += 4
            if (version == "24") q += 4 // customAttributeIndex
            // token skipped
            RawEventDef(nameIndex, typeIndex, add, remove, raise)
        }
    }

    private fun readGenericContainers(offset: Int, count: Int): List<RawGenericContainer> {
        checkRange(offset, count * 16, "genericContainers")
        nativeRows(offset, count, 16, 9, "29", 2) { p ->
            RawGenericContainer(p.int, p.int)
        }?.let { return it }
        return (0 until count).map { i ->
            val p = offset + i * 16
            val typeArgc = i32(p + 4)
            val genericParameterStart = i32(p + 12)
            RawGenericContainer(typeArgc, genericParameterStart)
        }
    }

    private fun readGenericParameters(offset: Int, count: Int): List<RawGenericParameter> {
        checkRange(offset, count * 16, "genericParameters")
        nativeRows(offset, count, 16, 10, "29", 1) { p ->
            RawGenericParameter(p.int)
        }?.let { return it }
        return (0 until count).map { i ->
            val p = offset + i * 16
            RawGenericParameter(u32(p + 4))
        }
    }

    private fun readStringLiterals(offset: Int, count: Int): List<RawStringLiteral> {
        checkRange(offset, count * 8, "stringLiterals")
        nativeRows(offset, count, 8, 11, "29", 2) { p ->
            RawStringLiteral(p.int, p.int)
        }?.let { return it }
        return (0 until count).map { i ->
            val p = offset + i * 8
            RawStringLiteral(u32(p), i32(p + 4))
        }
    }

    private fun readDefaultValues(offset: Int, count: Int): List<RawDefaultValue> {
        checkRange(offset, count * 12, "defaultValues")
        nativeRows(offset, count, 12, 12, "29", 3) { p ->
            RawDefaultValue(p.int, p.int, p.int)
        }?.let { return it }
        return (0 until count).map { i ->
            val p = offset + i * 12
            RawDefaultValue(i32(p), i32(p + 4), i32(p + 8))
        }
    }

    private fun readIntArray(offset: Int, count: Int): IntArray {
        if (count == 0) return IntArray(0)
        checkRange(offset, count * 4, "index array")
        return IntArray(count) { idx -> i32(offset + idx * 4) }
    }

    private fun typeName(typeIndex: Int): String {
        if (typeIndex < 0) return "?"
        val defIdx = byvalToDef[typeIndex] ?: return "type#$typeIndex"
        return qualifiedName(defIdx)
    }

    private fun qualifiedName(defIdx: Int): String {
        val def = typeDefs[defIdx]
        val chain = ArrayDeque<String>()
        var cur: Int? = defIdx
        val seen = HashSet<Int>()
        while (cur != null && cur >= 0 && cur < typeDefs.size && seen.add(cur)) {
            val d = typeDefs[cur]
            chain.addFirst(stringAt(d.nameIndex))
            cur = d.declaringTypeIndex.takeIf { it >= 0 }
        }
        val namespace = stringAt(def.namespaceIndex)
        val base = (if (namespace.isNotEmpty()) "$namespace." else "") + chain.joinToString(".")
        return base + genericSuffix(defIdx)
    }

    private fun genericSuffix(defIdx: Int): String {
        val containerIdx = typeDefs[defIdx].genericContainerIndex
        if (containerIdx < 0 || containerIdx >= genericContainers.size) return ""
        val container = genericContainers[containerIdx]
        if (container.typeArgc <= 0) return ""
        val first = container.genericParameterStart.coerceIn(0, genericParameters.size)
        val end = (container.genericParameterStart.toLong() + container.typeArgc)
            .coerceIn(0, genericParameters.size.toLong()).toInt()
        val names = (first until end).map { stringAt(genericParameters[it].nameIndex) }
        if (names.isEmpty()) return ""
        return "<" + names.joinToString(", ") + ">"
    }

    private fun methodName(methodIndex: Int): String? =
        if (methodIndex < 0 || methodIndex >= methodDefs.size) null
        else stringAt(methodDefs[methodIndex].nameIndex)

    private fun accessName(flags: Int): String = when (flags and 0x7) {
        1 -> "private"
        2 -> "private protected"
        3 -> "internal"
        4 -> "protected"
        5 -> "protected internal"
        6 -> "public"
        else -> ""
    }

    private fun buildType(typeIdx: Int): Il2CppTypeInfo {
        val def = typeDefs[typeIdx]
        val isValueType = def.bitfield and 0x1 != 0
        val isEnum = (def.bitfield shr 1) and 0x1 != 0
        val isInterface = def.flags and 0x20 != 0
        val kind = when {
            isEnum -> "enum"
            isInterface -> "interface"
            isValueType -> "struct"
            else -> "class"
        }
        val parent = if (def.parentIndex >= 0) typeName(def.parentIndex) else null
        val interfaces = (def.interfacesStart until def.interfacesStart + def.interfacesCount).mapNotNull { k ->
            if (k < 0 || k >= interfaceIndices.size) null else typeName(interfaceIndices[k])
        }
        val methods = (def.methodStart until def.methodStart + def.methodCount).mapNotNull { k ->
            if (k < 0 || k >= methodDefs.size) null else buildMethod(k)
        }
        val fields = (def.fieldStart until def.fieldStart + def.fieldCount).mapNotNull { k ->
            if (k < 0 || k >= fieldDefs.size) null else buildField(k)
        }
        val properties = (def.propertyStart until def.propertyStart + def.propertyCount).mapNotNull { k ->
            if (k < 0 || k >= propertyDefs.size) null else buildProperty(k)
        }
        val events = (def.eventStart until def.eventStart + def.eventCount).mapNotNull { k ->
            if (k < 0 || k >= eventDefs.size) null else buildEvent(k)
        }
        return Il2CppTypeInfo(
            index = typeIdx,
            namespace = stringAt(def.namespaceIndex),
            name = stringAt(def.nameIndex),
            qualifiedName = qualifiedName(typeIdx),
            kind = kind,
            access = accessName(def.flags),
            isAbstract = def.flags and 0x80 != 0,
            isSealed = def.flags and 0x100 != 0,
            parent = parent,
            interfaces = interfaces,
            methods = methods,
            fields = fields,
            properties = properties,
            events = events,
        )
    }

    private fun buildMethod(methodIdx: Int): Il2CppMethodInfo {
        val m = methodDefs[methodIdx]
        val parameters = (m.parameterStart until m.parameterStart + m.parameterCount).mapNotNull { k ->
            if (k < 0 || k >= parameterDefs.size) null
            else Il2CppParameterInfo(stringAt(parameterDefs[k].nameIndex), typeName(parameterDefs[k].typeIndex))
        }
        return Il2CppMethodInfo(
            name = stringAt(m.nameIndex),
            returnType = typeName(m.returnType),
            parameters = parameters,
            access = accessName(m.flags),
            isStatic = m.flags and 0x10 != 0,
            isVirtual = m.flags and 0x40 != 0,
            isAbstract = m.flags and 0x400 != 0,
        )
    }

    private fun buildField(fieldIdx: Int): Il2CppFieldInfo {
        val f = fieldDefs[fieldIdx]
        // The metadata field record carries no access flags (those live in
        // libil2cpp.so's runtime FieldInfo); type + constant default value
        // are the parts the metadata can provide.
        return Il2CppFieldInfo(
            name = stringAt(f.nameIndex),
            type = typeName(f.typeIndex),
            defaultValue = defaultValue(fieldIdx, f.typeIndex),
        )
    }

    private fun buildProperty(propertyIdx: Int): Il2CppPropertyInfo {
        val p = propertyDefs[propertyIdx]
        val getter = methodName(p.get)
        val setter = methodName(p.set)
        val type = when {
            p.get in methodDefs.indices -> typeName(methodDefs[p.get].returnType)
            p.set in methodDefs.indices -> {
                val setterDef = methodDefs[p.set]
                val firstParam = setterDef.parameterStart
                if (setterDef.parameterCount > 0 && firstParam in parameterDefs.indices) typeName(parameterDefs[firstParam].typeIndex) else "?"
            }
            else -> "?"
        }
        return Il2CppPropertyInfo(stringAt(p.nameIndex), type, getter, setter)
    }

    private fun buildEvent(eventIdx: Int): Il2CppEventInfo {
        val e = eventDefs[eventIdx]
        return Il2CppEventInfo(
            name = stringAt(e.nameIndex),
            type = typeName(e.typeIndex),
            adder = methodName(e.add),
            remover = methodName(e.remove),
            raiser = methodName(e.raise),
        )
    }

    /** Decode a constant default value (literal fields) from the data blob. */
    private fun defaultValue(fieldIdx: Int, fieldTypeIndex: Int): String? {
        val dv = fieldDefaults[fieldIdx] ?: return null
        val off = defaultValueDataOffset + dv.dataIndex
        if (off < 0 || off >= bytes.size) return null
        var typeNameForDecode = typeName(fieldTypeIndex)
        // Enums decode with their underlying type.
        val defIdx = byvalToDef[fieldTypeIndex]
        if (defIdx != null) {
            val def = typeDefs[defIdx]
            if ((def.bitfield shr 1) and 0x1 != 0 && def.elementTypeIndex >= 0) {
                typeNameForDecode = typeName(def.elementTypeIndex)
            }
        }
        return when (typeNameForDecode) {
            "System.Boolean" -> if (off < bytes.size) (bytes[off] != 0.toByte()).toString() else null
            "System.SByte" -> if (off < bytes.size) bytes[off].toString() else null
            "System.Byte" -> if (off < bytes.size) (bytes[off].toInt() and 0xFF).toString() else null
            "System.Int16" -> if (off + 1 < bytes.size) ((bytes[off].toInt() and 0xFF) or ((bytes[off + 1].toInt()) shl 8)).toShort().toString() else null
            "System.UInt16" -> if (off + 1 < bytes.size) u16(off).toString() else null
            "System.Int32" -> if (off + 3 < bytes.size) i32(off).toString() else null
            "System.UInt32" -> if (off + 3 < bytes.size) u32(off).toUInt().toString() else null
            "System.Int64" -> if (off + 7 < bytes.size) longAt(off).toString() else null
            "System.UInt64" -> if (off + 7 < bytes.size) longAt(off).toULong().toString() else null
            "System.Single" -> if (off + 3 < bytes.size) Float.fromBits(i32(off)).toString() else null
            "System.Double" -> if (off + 7 < bytes.size) Double.fromBits(longAt(off)).toString() else null
            "System.Char" -> if (off + 1 < bytes.size) "'${u16(off).toChar()}'" else null
            "System.Object" -> "null"
            else -> null
        }
    }

    private fun longAt(off: Int): Long {
        var value = 0L
        for (i in 0 until 8) value = value or ((bytes[off + i].toLong() and 0xFF) shl (8 * i))
        return value
    }

    companion object {
        fun parse(bytes: ByteArray, native: Boolean = true): Il2CppMetadata = Il2CppMetadataParser(bytes, native).parse()
    }
}
