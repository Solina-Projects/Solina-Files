mod archive_codec;
mod pack;
mod unpack;
mod seven;
mod trash;
mod rename;
mod rename_plan;
mod group_index;
mod storage_report;
mod moving;
mod move_inventory;
mod copy;
mod copy_tree;
mod queue;
mod queue_record;
mod compare;
mod sync_plan;
mod sync_snapshot;
mod download_record;
mod webdav_listing;
mod archive_tree;
mod dex_order;
mod archive_volumes;
mod zip_edit;
mod dex_index;
mod dex_tree;
mod panel_rows;
mod path_sets;
mod drop_target;
mod docx;
mod pdf_fold;
mod pdf_compression;
mod pdf_reader;
mod source_text;
mod source_search;
mod pdf_highlight;
mod apk_diff;
mod apk_bundle;
mod jks_records;
mod arsc_index;
mod arsc_translation;
mod vault_stream;
mod vault_index;
mod vault_commit;
mod sync_record;
mod remote_stream;
mod remote_inventory;
mod image_preview;
mod explorer_order;
mod duplicates;
mod archive_search;
mod content;
mod cancellation;
mod crypt;
mod fsscan;
mod hexio;
mod pdfium;
mod rar;
mod search;
mod name_match;
mod tooling;
mod axml;
mod android_xml;
mod axml_text;
mod boot_image;
mod text_diff;
mod archive_diff;
mod smali_flow;
mod smali_members;
mod arm64;
mod pdf_lexer;
mod pdf_xref;
mod office;
mod svg_path;
mod text_codec;
mod pdf_bidi;
mod pdf_layout;
mod pdf_pages;
mod file_parts;
mod hex_edit;
mod markdown_links;
mod image_geometry;
mod json_tool;
mod il2cpp;
mod payload;
mod bookmarks;
mod mounts;
mod rename_expand;
mod action_layout;
mod hex_formats;
mod smali_patch;
mod il2cpp_dump;
mod explorer_logic;
mod sync_archive_logic;
mod pdf_doc_logic;
mod editor_logic;
mod dex_logic;
mod vault_logic;
mod settings_remote_logic;

use jni::objects::{JByteArray, JFloatArray, JIntArray, JLongArray, JMethodID, JObject, JObjectArray, JString, JValue};
use jni::signature::{Primitive, ReturnType};
use jni::sys::{jboolean, jbyteArray, jint, jlong, jobjectArray, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;

use sha2::Digest;
use std::fs::File;
use std::io::{self, Read};
use zeroize::Zeroize;

const ALGO_CRC32: i32 = 0;
const ALGO_MD5: i32 = 1;
const ALGO_SHA1: i32 = 2;
const ALGO_SHA256: i32 = 3;

fn hex(bytes: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(bytes.len() * 2);
    for &byte in bytes {
        out.push(HEX[(byte >> 4) as usize] as char);
        out.push(HEX[(byte & 0x0f) as usize] as char);
    }
    out
}

fn digest_file<D: Digest>(file: &mut File) -> io::Result<String> {
    let mut hasher = D::new();
    let mut buffer = [0u8; 64 * 1024];
    loop {
        let read = file.read(&mut buffer)?;
        if read == 0 {
            break;
        }
        hasher.update(&buffer[..read]);
    }
    Ok(hex(&hasher.finalize()))
}

fn crc32_file(file: &mut File) -> io::Result<String> {
    let mut hasher = crc32fast::Hasher::new();
    let mut buf = [0u8; 65536];
    loop {
        let n = file.read(&mut buf)?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
    }
    Ok(format!("{:08x}", hasher.finalize()))
}

fn hash_file(path: &str, algo: i32) -> io::Result<String> {
    let mut file = File::open(path)?;
    match algo {
        ALGO_CRC32 => crc32_file(&mut file),
        ALGO_MD5 => digest_file::<md5::Md5>(&mut file),
        ALGO_SHA1 => digest_file::<sha1::Sha1>(&mut file),
        ALGO_SHA256 => digest_file::<sha2::Sha256>(&mut file),
        _ => Err(io::Error::new(io::ErrorKind::InvalidInput, "unknown algorithm")),
    }
}

fn java_string(env: &mut JNIEnv, s: &JString) -> Option<String> {
    env.get_string(s).ok().map(String::from)
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_toolBytes(
    mut env: JNIEnv, _this: JObject, op: jint, data: JByteArray, a: jint, b: jint,
) -> jbyteArray {
    if !matches!(env.get_array_length(&data), Ok(0..=33_554_432)) { return null_bytes(); }
    let Ok(mut data) = env.convert_byte_array(&data) else { return null_bytes(); };
    let result=tooling::bytes(op,&data,a,b);
    if op==58 { use zeroize::Zeroize; data.zeroize(); }
    match result { Some(out) => to_java(&mut env, &out), None => null_bytes() }
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_toolText(
    env: JNIEnv, _this: JObject, op: jint, data: jni::objects::JCharArray, arg: jint,
) -> jni::sys::jcharArray {
    let run = || {
        let n = env.get_array_length(&data).ok()?;
        if !(0..=8_000_000).contains(&n) { return None; }
        let mut chars = vec![0u16;n as usize];
        env.get_char_array_region(&data,0,&mut chars).ok()?;
        let out = tooling::text(op,&chars,arg)?;
        let result=env.new_char_array(out.len() as i32).ok()?;
        if !out.is_empty() {env.set_char_array_region(&result,0,&out).ok()?;}
        Some(result.into_raw())
    };
    run().unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_il2cppDump(
    mut env: JNIEnv, _this: JObject, metadata: JByteArray, apk_name: jni::objects::JCharArray,
) -> jbyteArray {
    if !matches!(env.get_array_length(&metadata), Ok(0..=33_554_432)) { return null_bytes(); }
    let Ok(metadata) = env.convert_byte_array(&metadata) else { return null_bytes(); };
    let Ok(n) = env.get_array_length(&apk_name) else { return null_bytes(); };
    if !(0..=65_535).contains(&n) { return null_bytes(); }
    let mut name = vec![0u16; n as usize];
    if n > 0 && env.get_char_array_region(&apk_name, 0, &mut name).is_err() { return null_bytes(); }
    match il2cpp_dump::dump(&metadata, &name) {
        Some(out) => to_java(&mut env, &out),
        None => null_bytes(),
    }
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_toolSearch(
    env: JNIEnv, _this: JObject, data: JByteArray, length: jint, pattern: JByteArray, reverse: jboolean,
) -> jint {
    let run = || {
        let n=env.get_array_length(&data).ok()?;
        let p=env.get_array_length(&pattern).ok()?;
        if !(0..=33_554_432).contains(&n) || !(0..=33_554_432).contains(&length) || length>n || !(1..=33_554_432).contains(&p) {return None;}
        if p>length {return Some(-1);}
        let hay=env.convert_byte_array(&data).ok()?;
        let needle=env.convert_byte_array(&pattern).ok()?;
        let hay=hay.get(..length as usize)?;
        let found=if reverse==JNI_TRUE {memchr::memmem::rfind(hay,&needle)}else{memchr::memmem::find(hay,&needle)};
        Some(found.map(|i|i as jint).unwrap_or(-1))
    };
    run().unwrap_or(-2)
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_toolNineColors(
    env: JNIEnv, _this: JObject, pixels: JIntArray, width: jint, height: jint, xs: JIntArray, ys: JIntArray,
) -> jni::sys::jintArray {
    let run = || {
        let (w,h)=(usize::try_from(width).ok()?,usize::try_from(height).ok()?);
        let n=w.checked_mul(h)?;
        if n>4_202_500 || n!=env.get_array_length(&pixels).ok()? as usize {return None;}
        let (nx,ny)=(env.get_array_length(&xs).ok()? as usize,env.get_array_length(&ys).ok()? as usize);
        if nx>4096||ny>4096{return None;}
        let (mut argb,mut x,mut y)=(vec![0;n],vec![0;nx],vec![0;ny]);
        env.get_int_array_region(&pixels,0,&mut argb).ok()?;
        env.get_int_array_region(&xs,0,&mut x).ok()?;
        env.get_int_array_region(&ys,0,&mut y).ok()?;
        let out=tooling::nine_colors(&argb,w,h,&x,&y)?;
        let result=env.new_int_array(out.len() as i32).ok()?;
        if !out.is_empty(){env.set_int_array_region(&result,0,&out).ok()?;}
        Some(result.into_raw())
    };
    run().unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_toolImageGeometry(
    env: JNIEnv, _this: JObject, pixels: JIntArray, width: jint, height: jint, quarter: jint, flips: jint,
) -> jni::sys::jintArray {
    let run = || {
        let w = usize::try_from(width).ok()?;
        let h = usize::try_from(height).ok()?;
        let n = w.checked_mul(h)?;
        if n == 0 || n > image_geometry::MAX_PIXELS || n != env.get_array_length(&pixels).ok()? as usize { return None; }
        let mut argb = vec![0;n];
        env.get_int_array_region(&pixels,0,&mut argb).ok()?;
        let out = image_geometry::transform(&argb,w,h,quarter,flips)?;
        let result=env.new_int_array(n as i32).ok()?;
        env.set_int_array_region(&result,0,&out).ok()?;
        Some(result.into_raw())
    };
    run().unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_toolImageFilter(
    env: JNIEnv, _this: JObject, pixels: JIntArray, matrix: JFloatArray,
) -> jni::sys::jintArray {
    let run = || {
        let n = env.get_array_length(&pixels).ok()? as usize;
        if n == 0 || n > image_geometry::MAX_PIXELS || env.get_array_length(&matrix).ok()? != 20 { return None; }
        let mut argb = vec![0;n];
        let mut coefficients = [0f32;20];
        env.get_int_array_region(&pixels,0,&mut argb).ok()?;
        env.get_float_array_region(&matrix,0,&mut coefficients).ok()?;
        let out = image_geometry::filter(&argb,&coefficients)?;
        let result=env.new_int_array(n as i32).ok()?;
        env.set_int_array_region(&result,0,&out).ok()?;
        Some(result.into_raw())
    };
    run().unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_toolFilePartsVersion(
    _env: JNIEnv, _this: JObject,
) -> jint { 1 }

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_toolFileParts(
    mut env: JNIEnv, _this: JObject, inputs: JObjectArray, outputs: JObjectArray,
    lengths: JLongArray, split: jboolean, stage: JString, progress: JObject,
) -> jint {
    fn paths(env: &mut JNIEnv, values: &JObjectArray) -> Option<Vec<std::path::PathBuf>> {
        let n = env.get_array_length(values).ok()?;
        if !(1..=10_000).contains(&n) { return None; }
        let mut out = Vec::with_capacity(n as usize);
        for i in 0..n {
            let value = JString::from(env.get_object_array_element(values, i).ok()?);
            let name = java_string(env, &value)?;
            env.delete_local_ref(value).ok()?;
            out.push(name.into());
        }
        Some(out)
    }
    let Some(inputs) = paths(&mut env, &inputs) else { return 1; };
    let Some(outputs) = paths(&mut env, &outputs) else { return 1; };
    let Some(stage) = java_string(&mut env, &stage) else { return 1; };
    let Ok(n) = env.get_array_length(&lengths) else { return 1; };
    if !(2..=10_000).contains(&n) { return 1; }
    let mut raw = vec![0i64; n as usize];
    if env.get_long_array_region(&lengths, 0, &mut raw).is_err() { return 1; }
    let Some(lengths) = raw.into_iter().map(|n| u64::try_from(n).ok()).collect::<Option<Vec<_>>>() else { return 1; };
    // Cache the callback method ID once: a large split must not accumulate
    // JNI local references on every 128 KiB read.
    let Ok(class) = env.get_object_class(&progress) else { return 1; };
    let Ok(report) = env.get_method_id(&class, "accept", "(J)V") else { return 1; };
    // Never clear a pending callback exception or retry after writing.
    match file_parts::run(&inputs, &outputs, &lengths, split != 0, &stage, |done| {
        // SAFETY: method ID was resolved on this exact receiver and signature.
        unsafe { env.call_method_unchecked(&progress, report, ReturnType::Primitive(Primitive::Void),
            &[JValue::Long(done).as_jni()]) }
            .map(|_| ()).map_err(|_| io::ErrorKind::Interrupted.into())
    }) {
        Ok(()) => 0,
        Err(e) if e.kind() == io::ErrorKind::AlreadyExists => 2,
        Err(_) => 1,
    }
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_toolBootRepack(
    mut env: JNIEnv,
    _this: JObject,
    dir: JString,
    stage: JString,
) -> jint {
    let Some(dir) = java_string(&mut env, &dir) else {
        return -1;
    };
    let Some(stage) = java_string(&mut env, &stage) else {
        return -1;
    };
    match boot_image::repack(std::path::Path::new(&dir), std::path::Path::new(&stage)) {
        Ok(()) => 0,
        Err(_) => -1,
    }
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_toolArchiveDiff(
    mut env: JNIEnv, _this: JObject, left: JString, right: JString,
) -> jbyteArray {
    let Some(left) = java_string(&mut env, &left) else { return null_bytes(); };
    let Some(right) = java_string(&mut env, &right) else { return null_bytes(); };
    match archive_diff::compare(std::path::Path::new(&left),std::path::Path::new(&right)) {
        Some(out)=>to_java(&mut env,&out), None=>null_bytes(),
    }
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_toolBootUnpack(
    mut env: JNIEnv, _this: JObject, source: JString, stage: JString, header: JByteArray,
) -> jint {
    if !matches!(env.get_array_length(&header),Ok(1580..=1660)) {return -1;}
    let Ok(header)=env.convert_byte_array(&header) else {return -1;};
    let Some(source)=java_string(&mut env,&source) else {return -1;};
    let Some(stage)=java_string(&mut env,&stage) else {return -1;};
    match boot_image::unpack(std::path::Path::new(&source),std::path::Path::new(&stage),&header) {
        Ok(())=>0, Err(_)=>-1,
    }
}

fn null_bytes() -> jbyteArray {
    std::ptr::null_mut()
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_version<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
) -> jstring {
    let v = format!("solina-native {}", env!("CARGO_PKG_VERSION"));
    env.new_string(v)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_hashFile<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    path: JString<'local>,
    algo: jint,
) -> jstring {
    let out = match java_string(&mut env, &path) {
        Some(p) => hash_file(&p, algo).unwrap_or_default(),
        None => String::new(),
    };
    env.new_string(out)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_fileSize<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    path: JString<'local>,
) -> jlong {
    match java_string(&mut env, &path) {
        Some(p) => hexio::file_size(&p).map(|s| s as jlong).unwrap_or(-1),
        None => -1,
    }
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_readRange<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    path: JString<'local>,
    offset: jlong,
    length: jint,
) -> jbyteArray {
    if offset < 0 || length < 0 {
        return null_bytes();
    }
    let Some(p) = java_string(&mut env, &path) else {
        return null_bytes();
    };
    match hexio::read_range(&p, offset as u64, length as usize) {
        Ok(bytes) => env
            .byte_array_from_slice(&bytes)
            .map(|a| a.into_raw())
            .unwrap_or_else(|_| null_bytes()),
        Err(_) => null_bytes(),
    }
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_indexOf<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    path: JString<'local>,
    pattern: JByteArray<'local>,
    from: jlong,
) -> jlong {
    let Some(p) = java_string(&mut env, &path) else {
        return -2;
    };
    let Ok(pat) = env.convert_byte_array(&pattern) else {
        return -2;
    };
    let from = if from < 0 { 0 } else { from as u64 };
    hexio::index_of(&p, &pat, from).unwrap_or(-2)
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_lastIndexOf<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    path: JString<'local>,
    pattern: JByteArray<'local>,
    from: jlong,
) -> jlong {
    if from < 0 {
        return -1;
    }
    let Some(p) = java_string(&mut env, &path) else {
        return -2;
    };
    let Ok(pat) = env.convert_byte_array(&pattern) else {
        return -2;
    };
    hexio::last_index_of(&p, &pat, from as u64).unwrap_or(-2)
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_writeBytes<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    path: JString<'local>,
    offset: jlong,
    data: JByteArray<'local>,
) -> jboolean {
    if offset < 0 {
        return JNI_FALSE;
    }
    let Some(p) = java_string(&mut env, &path) else {
        return JNI_FALSE;
    };
    let Ok(bytes) = env.convert_byte_array(&data) else {
        return JNI_FALSE;
    };
    match hexio::write_bytes(&p, offset as u64, &bytes) {
        Ok(()) => JNI_TRUE,
        Err(_) => JNI_FALSE,
    }
}

fn array_prefix(env: &mut JNIEnv, array: &JByteArray, length: jint) -> Option<Vec<u8>> {
    let mut bytes = env.convert_byte_array(array).ok()?;
    if length < 0 || length as usize > bytes.len() {
        bytes.zeroize();
        return None;
    }
    bytes.truncate(length as usize);
    Some(bytes)
}

fn to_java(env: &mut JNIEnv, bytes: &[u8]) -> jbyteArray {
    env.byte_array_from_slice(bytes)
        .map(|a| a.into_raw())
        .unwrap_or_else(|_| null_bytes())
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_encDeriveKey<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    password: JByteArray<'local>,
    salt: JByteArray<'local>,
    m_cost_kib: jint,
    t_cost: jint,
    p_cost: jint,
) -> jbyteArray {
    if m_cost_kib < 0 || t_cost < 0 || p_cost < 0 {
        return null_bytes();
    }
    let Ok(mut pw) = env.convert_byte_array(&password) else {
        return null_bytes();
    };
    let salt = env.convert_byte_array(&salt).ok();
    let key = salt.and_then(|s| crypt::derive_key(&pw, &s, m_cost_kib as u32, t_cost as u32, p_cost as u32).ok());
    pw.zeroize();
    match key {
        Some(mut k) => {
            let out = to_java(&mut env, &k);
            k.zeroize();
            out
        }
        None => null_bytes(),
    }
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_encSeal<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    key: JByteArray<'local>,
    nonce: JByteArray<'local>,
    aad: JByteArray<'local>,
    data: JByteArray<'local>,
    length: jint,
) -> jbyteArray {
    let (Ok(mut k), Ok(n), Ok(a)) = (env.convert_byte_array(&key), env.convert_byte_array(&nonce), env.convert_byte_array(&aad)) else {
        return null_bytes();
    };
    let Some(mut plain) = array_prefix(&mut env, &data, length) else {
        k.zeroize();
        return null_bytes();
    };
    let sealed = crypt::seal(&k, &n, &a, &plain);
    k.zeroize();
    plain.zeroize();
    match sealed {
        Ok(out) => to_java(&mut env, &out),
        Err(_) => null_bytes(),
    }
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_encOpen<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    key: JByteArray<'local>,
    nonce: JByteArray<'local>,
    aad: JByteArray<'local>,
    data: JByteArray<'local>,
    length: jint,
) -> jbyteArray {
    let (Ok(mut k), Ok(n), Ok(a)) = (env.convert_byte_array(&key), env.convert_byte_array(&nonce), env.convert_byte_array(&aad)) else {
        return null_bytes();
    };
    let Some(sealed) = array_prefix(&mut env, &data, length) else {
        k.zeroize();
        return null_bytes();
    };
    let opened = crypt::open(&k, &n, &a, &sealed);
    k.zeroize();
    match opened {
        Ok(mut plain) => {
            let out = to_java(&mut env, &plain);
            plain.zeroize();
            out
        }
        Err(_) => null_bytes(),
    }
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_rarList<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    path: JString<'local>,
    password: JString<'local>,
    status: JIntArray<'local>,
) -> jobjectArray {
    let null = std::ptr::null_mut();
    let Some(path) = java_string(&mut env, &path) else { return null };
    let mut password = if password.is_null() { None } else { java_string(&mut env, &password) };
    let (code, flags, entries) = match rar::list(&path, password.as_deref()) {
        Ok((flags, entries)) => (0, flags, entries),
        Err(code) => (code, 0, Vec::new()),
    };
    if let Some(ref mut password) = password { password.zeroize(); }
    let _ = env.set_int_array_region(&status, 0, &[code, flags as jint]);
    if code != 0 {
        return null;
    }
    let Ok(array) = env.new_object_array(entries.len() as jint, "java/lang/String", JObject::null()) else { return null };
    for (i, e) in entries.iter().enumerate() {
        let line = format!("{}\0{}\0{}\0{}\0{}\0{}", e.name, e.flags, e.size, e.packed, e.mtime_ms, e.crc);
        let Ok(js) = env.new_string(line) else { return null };
        if env.set_object_array_element(&array, i as jint, &js).is_err() {
            return null;
        }
        let _ = env.delete_local_ref(js);
    }
    array.into_raw()
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_rarExtract<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    path: JString<'local>,
    password: JString<'local>,
    sink: JObject<'local>,
) -> jint {
    let Some(path) = java_string(&mut env, &path) else { return rar::BAD_PATH };
    let mut password = if password.is_null() { None } else { java_string(&mut env, &password) };
    let mut jni_sink = match JniSink::new(&mut env, &sink) {
        Some(s) => s,
        None => return rar::SINK_ERROR,
    };
    let result = rar::extract(&path, password.as_deref(), &mut jni_sink);
    if let Some(ref mut password) = password { password.zeroize(); }
    result
}

struct JniSink<'a, 'local> {
    env: &'a mut JNIEnv<'local>,
    sink: &'a JObject<'local>,
    begin: JMethodID,
    write: JMethodID,
    end: JMethodID,
    buffer: JByteArray<'local>,
}

const RAR_CHUNK: usize = 256 * 1024;

impl<'a, 'local> JniSink<'a, 'local> {
    fn new(env: &'a mut JNIEnv<'local>, sink: &'a JObject<'local>) -> Option<Self> {
        let class = env.get_object_class(sink).ok()?;
        let begin = env.get_method_id(&class, "begin", "(Ljava/lang/String;JI)Z").ok()?;
        let write = env.get_method_id(&class, "write", "([BI)Z").ok()?;
        let end = env.get_method_id(&class, "end", "(Z)V").ok()?;
        let buffer = env.new_byte_array(RAR_CHUNK as jint).ok()?;
        Some(JniSink { env, sink, begin, write, end, buffer })
    }

    fn failed(&mut self) -> bool {
        self.env.exception_check().unwrap_or(true)
    }
}

impl rar::Sink for JniSink<'_, '_> {
    fn begin(&mut self, h: &rar::Header) -> Result<bool, ()> {
        let name = self.env.new_string(&h.name).map_err(|_| ())?;
        let r = unsafe {
            self.env.call_method_unchecked(
                self.sink,
                self.begin,
                ReturnType::Primitive(Primitive::Boolean),
                &[JValue::Object(&name).as_jni(), JValue::Long(h.size as jlong).as_jni(), JValue::Int(h.flags as jint).as_jni()],
            )
        };
        let _ = self.env.delete_local_ref(name);
        if self.failed() {
            return Err(());
        }
        r.and_then(|v| v.z()).map_err(|_| ())
    }

    fn data(&mut self, bytes: &[u8]) -> Result<bool, ()> {
        for chunk in bytes.chunks(RAR_CHUNK) {
            let signed = unsafe { std::slice::from_raw_parts(chunk.as_ptr() as *const i8, chunk.len()) };
            self.env.set_byte_array_region(&self.buffer, 0, signed).map_err(|_| ())?;
            let r = unsafe {
                self.env.call_method_unchecked(
                    self.sink,
                    self.write,
                    ReturnType::Primitive(Primitive::Boolean),
                    &[JValue::Object(&self.buffer).as_jni(), JValue::Int(chunk.len() as jint).as_jni()],
                )
            };
            if self.failed() {
                return Err(());
            }
            if !r.and_then(|v| v.z()).map_err(|_| ())? {
                return Ok(false);
            }
        }
        Ok(true)
    }

    fn end(&mut self, ok: bool) -> Result<(), ()> {
        let _ = unsafe {
            self.env.call_method_unchecked(
                self.sink,
                self.end,
                ReturnType::Primitive(Primitive::Void),
                &[JValue::Bool(if ok { JNI_TRUE } else { JNI_FALSE }).as_jni()],
            )
        };
        if self.failed() { Err(()) } else { Ok(()) }
    }
}

#[cfg(test)]
mod tests {
    use std::io::Write;
    use super::*;
    use std::sync::atomic::{AtomicU32, Ordering};

    static COUNTER: AtomicU32 = AtomicU32::new(0);

    fn tmp_file(bytes: &[u8]) -> std::path::PathBuf {
        let mut p = std::env::temp_dir();
        let id = COUNTER.fetch_add(1, Ordering::SeqCst);
        p.push(format!("solina_native_test_{}_{}.bin", std::process::id(), id));
        let mut f = File::create(&p).unwrap();
        f.write_all(bytes).unwrap();
        p
    }

    #[test]
    fn crc32_known_vector() {
        let p = tmp_file(b"123456789");
        assert_eq!(hash_file(p.to_str().unwrap(), ALGO_CRC32).unwrap(), "cbf43926");
        let _ = std::fs::remove_file(p);
    }

    #[test]
    fn md5_empty() {
        let p = tmp_file(b"");
        assert_eq!(
            hash_file(p.to_str().unwrap(), ALGO_MD5).unwrap(),
            "d41d8cd98f00b204e9800998ecf8427e"
        );
        let _ = std::fs::remove_file(p);
    }

    #[test]
    fn sha1_abc() {
        let p = tmp_file(b"abc");
        assert_eq!(
            hash_file(p.to_str().unwrap(), ALGO_SHA1).unwrap(),
            "a9993e364706816aba3e25717850c26c9cd0d89d"
        );
        let _ = std::fs::remove_file(p);
    }

    #[test]
    fn sha256_abc() {
        let p = tmp_file(b"abc");
        assert_eq!(
            hash_file(p.to_str().unwrap(), ALGO_SHA256).unwrap(),
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        );
        let _ = std::fs::remove_file(p);
    }

    #[test]
    fn unknown_algo_errors() {
        let p = tmp_file(b"x");
        assert!(hash_file(p.to_str().unwrap(), 99).is_err());
        let _ = std::fs::remove_file(p);
    }
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_listDir<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    path: JString<'local>,
) -> jbyteArray {
    let Some(p) = java_string(&mut env, &path) else {
        return null_bytes();
    };
    match fsscan::list_dir(&p) {
        Ok(bytes) => env
            .byte_array_from_slice(&bytes)
            .map(|a| a.into_raw())
            .unwrap_or_else(|_| null_bytes()),
        Err(_) => null_bytes(),
    }
}

// Keep in sync with NativeScan.kt. A zero-byte folder is still SCAN_OK.
const SCAN_FAILED: jint = 0;
const SCAN_OK: jint = 1;
const SCAN_CANCELLED: jint = -1;

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_beginScan(
    _env: JNIEnv, _this: JObject, token: jlong,
) -> jboolean {
    cancellation::begin(token) as jboolean
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_finishScan(
    _env: JNIEnv, _this: JObject, token: jlong,
) {
    cancellation::finish(token);
}

/// Fills the output with [bytes, files, dirs] only on success.
#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_dirStats<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    path: JString<'local>,
    token: jlong,
    out: JLongArray<'local>,
) -> jint {
    let Some(p) = java_string(&mut env, &path) else {
        return SCAN_FAILED;
    };
    match fsscan::dir_stats(&p, token) {
        Ok(Some(s)) => {
            if env.set_long_array_region(&out, 0, &[s.bytes, s.files, s.dirs]).is_ok() {
                SCAN_OK
            } else {
                SCAN_FAILED
            }
        }
        Ok(None) => SCAN_CANCELLED,
        Err(_) => SCAN_FAILED,
    }
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_cancelScan<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    token: jlong,
) {
    cancellation::cancel(token);
}



/// Fills the output with triples [bytes, files, dirs] in the same order as
/// child_names. The visible child folders are scanned in one native traversal.
#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_dirStatsBatch<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    path: JString<'local>,
    child_names: JObjectArray<'local>,
    token: jlong,
    out: JLongArray<'local>,
) -> jint {
    let Some(root) = java_string(&mut env, &path) else {
        return SCAN_FAILED;
    };
    let count = match env.get_array_length(&child_names) {
        Ok(n) => n,
        Err(_) => return SCAN_FAILED,
    };
    if count > 16 { return SCAN_FAILED; }
    let expected_len = (count as usize).saturating_mul(3);
    let out_len = match env.get_array_length(&out) {
        Ok(n) => n as usize,
        Err(_) => return SCAN_FAILED,
    };
    if out_len < expected_len {
        return SCAN_FAILED;
    }
    let mut names = Vec::with_capacity(count as usize);
    for index in 0..count {
        let obj = match env.get_object_array_element(&child_names, index) {
            Ok(value) => value,
            Err(_) => return SCAN_FAILED,
        };
        let jname = JString::from(obj);
        let name = java_string(&mut env, &jname);
        let _ = env.delete_local_ref(jname);
        if let Some(name) = name {
            names.push(name);
        } else {
            return SCAN_FAILED;
        }
    }
    if names.len() != count as usize {
        return SCAN_FAILED;
    }
    match fsscan::dir_stats_children(&root, &names, token) {
        Ok(Some(stats)) => {
            let mut values = Vec::with_capacity(names.len() * 3);
            for name in &names {
                let Some(s) = stats.get(name) else {
                    values.extend_from_slice(&[-1, -1, -1]);
                    continue;
                };
                values.extend_from_slice(&[s.bytes, s.files, s.dirs]);
            }
            if env.set_long_array_region(&out, 0, &values).is_ok() {
                SCAN_OK
            } else {
                SCAN_FAILED
            }
        }
        Ok(None) => SCAN_CANCELLED,
        Err(_) => SCAN_FAILED,
    }
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_openNamedSearch(
    mut env: JNIEnv, _this: JObject, root: JString, excluded: JObjectArray, options: JLongArray,
    pattern: JString, mode: jint, sensitive: jboolean,
) -> jlong {
    let Some(path) = java_string(&mut env, &root) else { return 0 };
    let mut args = [0i64; 8];
    if env.get_long_array_region(&options, 0, &mut args).is_err() { return 0; }
    let Ok(count) = env.get_array_length(&excluded) else { return 0 };
    let mut skip = Vec::new();
    for i in 0..count {
        let Ok(value) = env.get_object_array_element(&excluded, i) else { return 0 };
        let name = JString::from(value);
        let Some(text) = java_string(&mut env, &name) else { return 0 };
        let _ = env.delete_local_ref(name);
        skip.push(text.into());
    }
    let mut cursor = search::Search::new(path, skip, args);
    if mode != 0 {
        let Some(text) = java_string(&mut env, &pattern) else { return 0 };
        cursor.matcher = name_match::NameMatch::compile(&text, mode as i64, sensitive != 0);
    }
    search::open(cursor)
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_readSearch(
    mut env: JNIEnv, _this: JObject, id: jlong,
) -> jbyteArray {
    search::next(id).map(|page| to_java(&mut env, &page)).unwrap_or_else(null_bytes)
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_closeSearch(
    _env: JNIEnv, _this: JObject, id: jlong,
) {
    search::take(id);
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_findText(
    mut env: JNIEnv, _this: JObject, path: JString, pattern: JString,
    sensitive: jboolean, regex: jboolean, limit: jint, token: jlong,
) -> jbyteArray {
    let Some(path) = java_string(&mut env, &path) else { return null_bytes() };
    let Some(pattern) = java_string(&mut env, &pattern) else { return null_bytes() };
    let Ok(file) = File::open(path) else { return null_bytes() };
    match content::scan(file, &pattern, sensitive != 0, regex != 0, limit.max(1) as usize, token) {
        Ok(Some(bytes)) => to_java(&mut env, &bytes),
        Err(e) if e.kind() == io::ErrorKind::Interrupted && cancellation::is_cancelled(token) => to_java(&mut env, &[1]),
        _ => null_bytes(),
    }
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_duplicateSummary(
    mut env: JNIEnv, _this: JObject, paths: JObjectArray, token: jlong, out: JIntArray, bytes: JLongArray,
) -> jint {
    let Ok(count) = env.get_array_length(&paths) else { return SCAN_FAILED };
    if env.get_array_length(&out).ok() != Some(count) { return SCAN_FAILED; }
    let mut names = Vec::with_capacity(count as usize);
    for i in 0..count {
        if cancellation::is_cancelled(token) { return SCAN_CANCELLED; }
        let Ok(value) = env.get_object_array_element(&paths, i) else { return SCAN_FAILED };
        let name = JString::from(value);
        let Some(path) = java_string(&mut env, &name) else { return SCAN_FAILED };
        let _ = env.delete_local_ref(name);
        names.push(path);
    }
    let Some((groups, recoverable)) = duplicates::scan(&names, token) else { return SCAN_CANCELLED };
    if env.set_long_array_region(&bytes, 0, &[recoverable]).is_err() { return SCAN_FAILED; }
    if env.set_int_array_region(&out, 0, &groups).is_ok() { SCAN_OK } else { SCAN_FAILED }
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_analysisCandidates(
    mut env: JNIEnv, _this: JObject, path: JString, token: jlong, hidden: jboolean, query: JString,
) -> jbyteArray {
    let Some(path) = java_string(&mut env, &path) else { return null_bytes() };
    let Some(query) = java_string(&mut env, &query) else { return null_bytes() };
    match fsscan::analysis_candidates(&path, token, hidden != JNI_FALSE, &query) {
        Ok(data) => to_java(&mut env, &data),
        Err(_) => null_bytes(),
    }
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_analysisEntries(
    mut env: JNIEnv, _this: JObject, path: JString, token: jlong,
) -> jbyteArray {
    let Some(path) = java_string(&mut env, &path) else { return null_bytes() };
    match fsscan::list_entries(&path, token) {
        Ok(data) => to_java(&mut env, &data),
        _ => null_bytes(),
    }
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_orderIndices(
    env: JNIEnv, _this: JObject, text: jni::objects::JCharArray, rows: JIntArray,
    values: JLongArray, query_len: jint, options: jint,
) -> jni::sys::jintArray {
    let compute = || {
        let count = env.get_array_length(&rows).ok()? as usize;
        let length = env.get_array_length(&text).ok()? as usize;
        if count > 250_000 || length > 8_000_000 { return None; }
        let mut keys = vec![0; length];
        let mut descriptors = vec![0; count];
        let mut numbers = vec![0; count];
        env.get_char_array_region(&text, 0, &mut keys).ok()?;
        env.get_int_array_region(&rows, 0, &mut descriptors).ok()?;
        env.get_long_array_region(&values, 0, &mut numbers).ok()?;
        let indices = explorer_order::order(&keys, &descriptors, &numbers, query_len as usize, options)?;
        let result = env.new_int_array(indices.len() as i32).ok()?;
        if !indices.is_empty() { env.set_int_array_region(&result, 0, &indices).ok()?; }
        Some(result.into_raw())
    };
    compute().unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_planSync(
    mut env: JNIEnv, _this: JObject, facts: JIntArray, direction: jint, mirror: jboolean,
) -> jbyteArray {
    let count = match env.get_array_length(&facts) {
        Ok(n) if (0..=100_000).contains(&n) => n as usize,
        _ => return null_bytes(),
    };
    let mut rows = vec![0; count];
    if env.get_int_array_region(&facts, 0, &mut rows).is_err() { return null_bytes(); }
    match sync_plan::plan(&rows, direction, mirror != 0) {
        Some(bytes) => to_java(&mut env, &bytes),
        None => null_bytes(),
    }
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_syncSnapshotVersion(
    _env: JNIEnv, _this: JObject,
) -> jint { 1 }

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_syncSnapshot(
    mut env: JNIEnv, _this: JObject, root: JString, hashes: jboolean, active: JObject,
) -> jbyteArray {
    let Some(root)=java_string(&mut env,&root) else{return null_bytes();};
    let Ok(class)=env.get_object_class(&active) else{return null_bytes();};
    let Ok(check)=env.get_method_id(&class,"run","()V") else{return null_bytes();};
    let result=sync_snapshot::snapshot(root.as_ref(),hashes!=0,||{
        // SAFETY: cached method ID for this Runnable, no local refs in loop.
        unsafe {env.call_method_unchecked(&active,check,ReturnType::Primitive(Primitive::Void),&[])}
            .map(|_|()).map_err(|_|sync_snapshot::Error::Cancelled)
    });
    if env.exception_check().unwrap_or(true) {return null_bytes();}
    let out=result.unwrap_or_else(|e|e.packet());
    to_java(&mut env,&out)
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_compareTextPair(
    mut env: JNIEnv, _this: JObject, left: JString, right: JString, token: jlong,
) -> jbyteArray {
    let Some(left) = java_string(&mut env, &left) else { return null_bytes() };
    let Some(right) = java_string(&mut env, &right) else { return null_bytes() };
    match compare::text_pair(left.as_ref(), right.as_ref(), token) {
        Ok(bytes) => to_java(&mut env, &bytes),
        Err(_) => to_java(&mut env, &[2]),
    }
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_comparePaths(
    mut env: JNIEnv, _this: JObject, left: JString, right: JString, folders: jboolean, token: jlong,
) -> jbyteArray {
    let Some(left) = java_string(&mut env, &left) else { return null_bytes() };
    let Some(right) = java_string(&mut env, &right) else { return null_bytes() };
    match compare::run(left.as_ref(), right.as_ref(), folders != 0, token) {
        Ok(bytes) => to_java(&mut env, &bytes),
        Err(_) => null_bytes(),
    }
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_previewSample(
    _env: JNIEnv, _this: JObject, width: jint, height: jint, side: jint, pixels: jlong,
) -> jint {
    image_preview::sample_size(width, height, side, pixels)
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_encodePreviewPng(
    env: JNIEnv, _this: JObject, argb: JIntArray, width: jint, height: jint, extras: JByteArray,
) -> jbyteArray {
    let result = (|| -> Option<Vec<u8>> {
        let count = image_preview::png_pixels(width, height)?;
        if (env.get_array_length(&argb).ok()? as usize) < count
            || env.get_array_length(&extras).ok()? as usize > image_preview::MAX_EXTRA { return None; }
        let metadata = env.convert_byte_array(&extras).ok()?;
        image_preview::encode_png(width, height, &metadata, |y, row| {
            env.get_int_array_region(&argb, y * width, row)
                .map_err(|_| io::Error::from(io::ErrorKind::InvalidData))
        }).ok()
    })();
    if env.exception_check().unwrap_or(true) { return null_bytes(); }
    result.and_then(|bytes| env.byte_array_from_slice(&bytes).ok())
        .map(|bytes| bytes.into_raw()).unwrap_or_else(null_bytes)
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_remoteStreamVersion(
    _env: JNIEnv, _this: JObject,
) -> jint { 1 }

// Receipt format: signed LE byte count followed by optional SHA-256 (32 bytes).
// No Java exception is cleared: a throwing stream/progress callback must reach
// the original caller and must never trigger a second copy.
#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_remoteStreamCopy(
    mut env: JNIEnv, _this: JObject, input: JObject, output: JObject,
    expected: jlong, hashing: jboolean, progress: JObject,
) -> jbyteArray {
    use remote_stream::{Counter, ReadStep, CHUNK};
    let result = (|| -> Option<Vec<u8>> {
        let mut count = Counter::new(expected).ok()?;
        let buffer = env.new_byte_array(CHUNK as jint).ok()?;
        let input_class = env.get_object_class(&input).ok()?;
        let output_class = env.get_object_class(&output).ok()?;
        let progress_class = env.get_object_class(&progress).ok()?;
        let read = env.get_method_id(&input_class, "read", "([BII)I").ok()?;
        let write = env.get_method_id(&output_class, "write", "([BII)V").ok()?;
        let report = env.get_method_id(&progress_class, "accept", "(J)V").ok()?;
        let mut hasher = (hashing != 0).then(sha2::Sha256::new);
        let mut bytes = if hasher.is_some() { vec![0i8; CHUNK] } else { Vec::new() };
        // SAFETY: cached IDs are resolved on the actual receiver classes, with
        // exactly the argument/return types used below; all local refs live
        // throughout the call. JNI reports pending exceptions as errors.
        unsafe {
            env.call_method_unchecked(&progress, report, ReturnType::Primitive(Primitive::Void),
                &[JValue::Long(0).as_jni()]).ok()?;
            loop {
                let n = env.call_method_unchecked(&input, read, ReturnType::Primitive(Primitive::Int),
                    &[JValue::Object(&buffer).as_jni(), JValue::Int(0).as_jni(), JValue::Int(CHUNK as jint).as_jni()]).ok()?.i().ok()?;
                match count.accept(n).ok()? {
                    ReadStep::End => break,
                    ReadStep::Again => {
                        env.call_method_unchecked(&progress, report, ReturnType::Primitive(Primitive::Void),
                            &[JValue::Long(count.total()).as_jni()]).ok()?;
                    }
                    ReadStep::Bytes(n) => {
                        if let Some(ref mut digest) = hasher {
                            env.get_byte_array_region(&buffer, 0, &mut bytes[..n]).ok()?;
                            // Java signed bytes have exactly the same bit representation.
                            digest.update(std::slice::from_raw_parts(bytes.as_ptr().cast::<u8>(), n));
                        }
                        env.call_method_unchecked(&output, write, ReturnType::Primitive(Primitive::Void),
                            &[JValue::Object(&buffer).as_jni(), JValue::Int(0).as_jni(), JValue::Int(n as jint).as_jni()]).ok()?;
                        env.call_method_unchecked(&progress, report, ReturnType::Primitive(Primitive::Void),
                            &[JValue::Long(count.total()).as_jni()]).ok()?;
                    }
                }
            }
        }
        let mut receipt = count.total().to_le_bytes().to_vec();
        if let Some(digest) = hasher { receipt.extend_from_slice(&digest.finalize()); }
        Some(receipt)
    })();
    // Never call JNI allocation while a Java exception is pending.
    if env.exception_check().unwrap_or(true) { return null_bytes(); }
    result.and_then(|r| env.byte_array_from_slice(&r).ok()).map(|r| r.into_raw()).unwrap_or_else(null_bytes)
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_queueRecovery(
    env: JNIEnv, _this: JObject, packet: JByteArray,
) -> jni::sys::jintArray {
    let run = || {
        let n=env.get_array_length(&packet).ok()?;
        if !(1..=33_554_432).contains(&n) { return None; }
        let bytes=env.convert_byte_array(&packet).ok()?;
        let indices=queue_record::recovery(&bytes)?;
        let out=env.new_int_array(indices.len() as i32).ok()?;
        env.set_int_array_region(&out,0,&indices).ok()?;
        Some(out.into_raw())
    };
    run().unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_saveQueueRecord(
    mut env: JNIEnv, _this: JObject, path: JString, data: JByteArray,
) -> jboolean {
    let Some(path) = java_string(&mut env, &path) else { return JNI_FALSE };
    if !matches!(env.get_array_length(&data), Ok(1..=33_554_432)) { return JNI_FALSE; }
    let Ok(bytes) = env.convert_byte_array(&data) else { return JNI_FALSE };
    queue::save(std::path::Path::new(&path), &bytes).is_ok() as jboolean
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_publishNewFile(
    mut env: JNIEnv, _this: JObject, part: JString, target: JString,
) -> jboolean {
    let Some(part)=java_string(&mut env,&part) else{return JNI_FALSE;};
    let Some(target)=java_string(&mut env,&target) else{return JNI_FALSE;};
    copy::publish_sibling(part.as_ref(),target.as_ref()).is_ok() as jboolean
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_copyTreeVersion(
    _env: JNIEnv, _this: JObject,
) -> jint { 1 }

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_copyTree(
    mut env: JNIEnv, _this: JObject, source: JString, target: JString, temp: JString,
    replace: jboolean, keep_time: jboolean, progress: JObject,
) -> jbyteArray {
    let Some(src)=java_string(&mut env,&source) else{return null_bytes();};
    let Some(dst)=java_string(&mut env,&target) else{return null_bytes();};
    let Some(tmp)=java_string(&mut env,&temp) else{return null_bytes();};
    let Ok(class)=env.get_object_class(&progress) else{return null_bytes();};
    let Ok(report)=env.get_method_id(&class,"accept","(J)V") else{return null_bytes();};
    let result=copy_tree::run(src.as_ref(),dst.as_ref(),&tmp,replace!=0,keep_time!=0,|n|{
        // SAFETY: cached method resolved on this receiver; no local refs in loop.
        unsafe {env.call_method_unchecked(&progress,report,ReturnType::Primitive(Primitive::Void),
            &[JValue::Long(n).as_jni()])}.map(|_|()).map_err(|_|io::ErrorKind::Interrupted.into())
    });
    if env.exception_check().unwrap_or(true){return null_bytes();}
    match result {Ok(bytes)=>to_java(&mut env,&bytes),Err(_)=>null_bytes()}
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_verifiedCopy(
    mut env: JNIEnv, _this: JObject, source: JString, target: JString, part: JString,
    overwrite: jboolean, progress: JObject,
) -> jint {
    let Some(src) = java_string(&mut env, &source) else { return 1 };
    let Some(dst) = java_string(&mut env, &target) else { return 1 };
    let Some(tmp) = java_string(&mut env, &part) else { return 1 };
    let result = copy::run(src.as_ref(), dst.as_ref(), tmp.as_ref(), overwrite != 0, |count| {
        env.call_method(&progress, "accept", "(J)V", &[JValue::Long(count)])
            .map(|_| ()).map_err(|_| io::ErrorKind::Interrupted.into())
    });
    match result {
        Ok(()) => 0,
        Err(e) if e.raw_os_error() == Some(libc::ENOSPC) => 2,
        Err(e) if e.kind() == io::ErrorKind::InvalidData => 3,
        Err(_) => 1,
    }
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_moveLocal(
    mut env: JNIEnv, _this: JObject, source: JString, target: JString, temp_name: JString,
    overwrite: jboolean, progress: JObject,
) -> jint {
    let Some(src) = java_string(&mut env, &source) else { return 0 };
    let Some(dst) = java_string(&mut env, &target) else { return 0 };
    let Some(temp) = java_string(&mut env, &temp_name) else { return 0 };
    moving::run(src.as_ref(), dst.as_ref(), &temp, overwrite != 0, |count| {
        env.call_method(&progress, "accept", "(J)V", &[JValue::Long(count)])
            .map(|_| ()).map_err(|_| io::ErrorKind::Interrupted.into())
    }).unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_renameGroup(
    mut env: JNIEnv, _this: JObject, paths: JObjectArray, direct: jboolean, out: JIntArray,
) -> jboolean {
    let Ok(count) = env.get_array_length(&paths) else { return JNI_FALSE };
    if count <= 0 || count % 3 != 0 || env.get_array_length(&out).ok() != Some(count / 3) {
        return JNI_FALSE;
    }
    let mut names = Vec::with_capacity(count as usize);
    for i in 0..count {
        let Ok(value) = env.get_object_array_element(&paths, i) else { return JNI_FALSE };
        let name = JString::from(value);
        let Some(path) = java_string(&mut env, &name) else { return JNI_FALSE };
        let _ = env.delete_local_ref(name);
        names.push(std::path::PathBuf::from(path));
    }
    let states = rename::run(&names, direct != 0, copy::publish_new);
    env.set_int_array_region(&out, 0, &states).is_ok() as jboolean
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_trashItem(
    mut env: JNIEnv, _this: JObject, root: JString, id: JString, expected: JString,
) -> jstring {
    let Some(root) = java_string(&mut env, &root) else { return std::ptr::null_mut() };
    let Some(id) = java_string(&mut env, &id) else { return std::ptr::null_mut() };
    let Some(expected) = java_string(&mut env, &expected) else { return std::ptr::null_mut() };
    trash::item(root.as_ref(), &id, &expected)
        .and_then(|stamp| env.new_string(stamp).ok())
        .map_or(std::ptr::null_mut(), |s| s.into_raw())
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_walkArchive(
    mut env: JNIEnv, _this: JObject, path: JString, tar: jboolean, extracting: jboolean, sink: JObject,
) -> jint {
    let Some(path) = java_string(&mut env, &path) else { return -1 };
    let Ok(buffer) = env.new_byte_array(65536) else { return -1 };
    let result = unpack::walk(&path, tar != 0, extracting != 0, |event|
        archive_event(&mut env, &sink, &buffer, event));
    match result { Ok(()) => 1, Err(e) if e.kind()==io::ErrorKind::Unsupported => 0, Err(_) => -1 }
}

fn archive_event(
    env: &mut JNIEnv, sink: &JObject, buffer: &JByteArray, event: unpack::Event<'_>,
) -> Option<bool> {
        use unpack::Event::*;
        match event {
            Header(name, size, packed, time, flags) => {
                let s = env.new_string(name).ok()?;
                let answer = env.call_method(sink,"begin","(Ljava/lang/String;JJJI)Z",
                    &[JValue::Object(&s),JValue::Long(size),JValue::Long(packed),JValue::Long(time),JValue::Int(flags)]).ok()?.z().ok()?;
                env.delete_local_ref(s).ok()?;
                Some(answer)
            }
            Data(bytes) => {
                // Java bytes have identical layout and signed representation.
                let signed = unsafe { std::slice::from_raw_parts(bytes.as_ptr().cast::<i8>(), bytes.len()) };
                env.set_byte_array_region(buffer,0,signed).ok()?;
                env.call_method(sink,"write","([BI)V",&[JValue::Object(buffer),JValue::Int(bytes.len() as i32)]).ok()?;
                Some(true)
            }
            End => { env.call_method(sink,"finish","()V",&[]).ok()?; Some(true) }
            Check => { env.call_method(sink,"checkpoint","()V",&[]).ok()?; Some(true) }
        }
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_walkRar(
    mut env: JNIEnv, _this: JObject, path: JString, password: JString, mode: jint, sink: JObject,
) -> jint {
    let Some(path) = java_string(&mut env, &path) else { return rar::BAD_PATH };
    let mut password = if password.is_null() { None } else { java_string(&mut env, &password) };
    let Ok(buffer) = env.new_byte_array(65536) else { return rar::SINK_ERROR };
    let result = rar::walk(&path, password.as_deref(), mode, |event| archive_event(&mut env, &sink, &buffer, event));
    if let Some(ref mut password) = password { password.zeroize(); }
    result
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_walkSevenZ(
    mut env: JNIEnv, _this: JObject, path: JString, password: JString, mode: jint, sink: JObject,
) -> jint {
    let Some(path) = java_string(&mut env, &path) else { return -1 };
    let mut password = if password.is_null() { None } else { java_string(&mut env, &password) };
    let Ok(buffer) = env.new_byte_array(65536) else { return -1 };
    let result = seven::walk(&path, password.as_deref(), mode, |event|
        archive_event(&mut env, &sink, &buffer, event));
    if let Some(ref mut password) = password { password.zeroize(); }
    result
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_createArchive(
    mut env: JNIEnv, _this: JObject, paths: JObjectArray, dest: JString, temporary: JString,
    format: jint, level: jint, progress: JObject,
) -> jint {
    let Some(dest) = java_string(&mut env, &dest) else { return -1 };
    let Some(temporary) = java_string(&mut env, &temporary) else { return -1 };
    let Ok(count) = env.get_array_length(&paths) else { return -1 };
    if count <= 0 || count % 2 != 0 || count > 100000 || level < 0 { return -1; }
    let mut manifest = Vec::with_capacity((count / 2) as usize);
    let mut next = |i| -> Option<String> {
        let obj = JString::from(env.get_object_array_element(&paths, i).ok()?);
        let value = java_string(&mut env, &obj)?;
        env.delete_local_ref(obj).ok()?;
        Some(value)
    };
    for i in (0..count).step_by(2) {
        let (Some(path), Some(name)) = (next(i), next(i+1)) else { return -1 };
        manifest.push((path, name));
    }
    match pack::create(manifest, dest.as_ref(), &temporary, format, level as usize, |i| {
        env.call_method(&progress, "accept", "(I)V", &[JValue::Int(i as i32)])
            .map(|_| ()).map_err(|_| io::ErrorKind::Interrupted.into())
    }) {
        Ok(()) => 1,
        Err(_) => -1,
    }
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_vaultStreamVersion(
    _env: JNIEnv, _this: JObject,
) -> jint { 1 }

// Java owns the scratch byte array and wipes it in a finally block even on
// callback failure. Rust key and plaintext buffers are zeroized on every exit.
#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_vaultStream(
    mut env: JNIEnv, _this: JObject, input: JObject, output: JObject, scratch: JByteArray,
    key: JByteArray, id: JByteArray, prefix: JByteArray, log: jint, decrypt: jboolean,
    active: JObject, progress: JObject,
) -> jlong {
    use vault_stream::{Error, Pipe, SCRATCH};
    use zeroize::Zeroizing;
    struct JavaPipe<'a,'b,'c> {
        env: &'a mut JNIEnv<'b>,
        input: JObject<'c>, output: JObject<'c>, scratch: JByteArray<'c>,
        active: JObject<'c>, progress: JObject<'c>,
        read: JMethodID, write: JMethodID, check: JMethodID, report: JMethodID,
    }
    impl Pipe for JavaPipe<'_, '_, '_> {
        fn read(&mut self,buf:&mut[u8])->Result<usize,Error>{
            if buf.len()>SCRATCH{return Err(Error::Invalid);}
            for _ in 0..16 {
                // SAFETY: method ID and argument types match InputStream.read.
                let n=unsafe{self.env.call_method_unchecked(&self.input,self.read,
                    ReturnType::Primitive(Primitive::Int),
                    &[JValue::Object(&self.scratch).as_jni(),JValue::Int(0).as_jni(),JValue::Int(buf.len() as jint).as_jni()])}
                    .map_err(|_|Error::Io)?.i().map_err(|_|Error::Io)?;
                if n==-1{return Ok(0);}
                if n<0||n as usize>buf.len(){return Err(Error::Io);}
                if n==0 {self.active()?;continue;}
                // SAFETY: same byte representation and bounded slice length.
                let signed=unsafe{std::slice::from_raw_parts_mut(buf.as_mut_ptr().cast::<i8>(),n as usize)};
                self.env.get_byte_array_region(&self.scratch,0,signed).map_err(|_|Error::Io)?;
                return Ok(n as usize);
            }
            Err(Error::Io)
        }
        fn write(&mut self,buf:&[u8])->Result<(),Error>{
            if buf.len()>SCRATCH{return Err(Error::Invalid);}
            let signed=unsafe{std::slice::from_raw_parts(buf.as_ptr().cast::<i8>(),buf.len())};
            self.env.set_byte_array_region(&self.scratch,0,signed).map_err(|_|Error::Io)?;
            unsafe{self.env.call_method_unchecked(&self.output,self.write,
                ReturnType::Primitive(Primitive::Void),
                &[JValue::Object(&self.scratch).as_jni(),JValue::Int(0).as_jni(),JValue::Int(buf.len() as jint).as_jni()])}
                .map(|_|()).map_err(|_|Error::Io)
        }
        fn active(&mut self)->Result<(),Error>{
            unsafe{self.env.call_method_unchecked(&self.active,self.check,ReturnType::Primitive(Primitive::Void),&[])}
                .map(|_|()).map_err(|_|Error::Locked)
        }
        fn progress(&mut self,total:i64)->Result<(),Error>{
            unsafe{self.env.call_method_unchecked(&self.progress,self.report,ReturnType::Primitive(Primitive::Void),&[JValue::Long(total).as_jni()])}
                .map(|_|()).map_err(|_|Error::Io)
        }
    }
    let run=(||->Option<i64>{
        if env.get_array_length(&key).ok()!=Some(32)||env.get_array_length(&id).ok()!=Some(16)
            ||env.get_array_length(&scratch).ok()!=Some(SCRATCH as i32)
            ||env.get_array_length(&prefix).ok()!=Some(if decrypt!=0{0}else{19}) {return None;}
        let key=Zeroizing::new(env.convert_byte_array(&key).ok()?);
        let id=env.convert_byte_array(&id).ok()?;
        let prefix=env.convert_byte_array(&prefix).ok()?;
        let read=env.get_method_id(env.get_object_class(&input).ok()?,"read","([BII)I").ok()?;
        let write=env.get_method_id(env.get_object_class(&output).ok()?,"write","([BII)V").ok()?;
        let check=env.get_method_id(env.get_object_class(&active).ok()?,"run","()V").ok()?;
        let report=env.get_method_id(env.get_object_class(&progress).ok()?,"accept","(J)V").ok()?;
        let mut pipe=JavaPipe{env:&mut env,input,output,scratch,active,progress,read,write,check,report};
        Some(match vault_stream::run(&mut pipe,&key,&id,&prefix,u8::try_from(log).ok()?,decrypt!=0){
            Ok(n)=>n,Err(Error::Auth|Error::Invalid)=>-2,Err(Error::TooLarge)=>-3,Err(Error::Locked)=>-4,Err(Error::Io)=>-1,
        })
    })();
    run.unwrap_or(-1)
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_syncRecord(
    mut env: JNIEnv, _this: JObject, data: JByteArray, to_disk: jboolean, pending: jboolean,
) -> jbyteArray {
    if !matches!(env.get_array_length(&data),Ok(0..=41_943_040)){return to_java(&mut env,&[]);}
    let Ok(data)=env.convert_byte_array(&data) else{return null_bytes();};
    to_java(&mut env,&sync_record::transcode(&data,to_disk!=0,pending!=0))
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_zipEdit(
    mut env: JNIEnv, _this: JObject, path:JString, temp:JString, mode:jint, names:JObjectArray, files:JObjectArray,
)->jint{
    fn strings(env:&mut JNIEnv,array:&JObjectArray)->Option<Vec<String>>{
        let n=env.get_array_length(array).ok()?;
        if !(0..=50_000).contains(&n){return None;}
        let mut out=Vec::with_capacity(n as usize);let mut budget=0usize;
        for i in 0..n{
            let j=JString::from(env.get_object_array_element(array,i).ok()?);
            let s=java_string(env,&j)?;env.delete_local_ref(j).ok()?;
            budget=budget.checked_add(s.len())?;if budget>32*1024*1024{return None;}
            out.push(s);
        }
        Some(out)
    }
    let Some(path)=java_string(&mut env,&path) else{return -1;};
    let Some(temp)=java_string(&mut env,&temp) else{return -1;};
    let Some(names)=strings(&mut env,&names) else{return -1;};
    let Some(files)=strings(&mut env,&files) else{return -1;};
    zip_edit::edit(path.as_ref(),&temp,mode,names,files)
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_dexScan(
    mut env:JNIEnv,_this:JObject,path:JString,names:JObjectArray,mode:jint,query:jni::objects::JCharArray,sensitive:jboolean,expected:JLongArray,
)->jbyteArray{
    let Some(path)=java_string(&mut env,&path) else{return null_bytes();};
    let Ok(count)=env.get_array_length(&names) else{return null_bytes();};
    if !(1..=512).contains(&count){return null_bytes();}
    let mut entries=Vec::with_capacity(count as usize);
    for i in 0..count{
        let Ok(value)=env.get_object_array_element(&names,i) else{return null_bytes();};
        let value=JString::from(value);
        let Some(name)=java_string(&mut env,&value) else{return null_bytes();};
        let _=env.delete_local_ref(value);
        if name.len()>65535{return null_bytes();}
        entries.push(name);
    }
    let Ok(n)=env.get_array_length(&query) else{return null_bytes();};if !(0..=4096).contains(&n){return null_bytes();}
    let mut q=vec![0u16;n as usize];
    if env.get_char_array_region(&query,0,&mut q).is_err(){return null_bytes();}
    let Ok(count)=env.get_array_length(&expected) else{return null_bytes();};
    let mut identity=[0i64;7];
    if count!=0 && (count!=7 || env.get_long_array_region(&expected,0,&mut identity).is_err()){return null_bytes();}
    match dex_index::scan(path.as_ref(),&entries,mode,&q,sensitive!=0,(count==7).then_some(&identity[..])){
        Some(bytes)=>to_java(&mut env,&bytes),None=>null_bytes(),
    }
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_dexIdentity(
    mut env:JNIEnv,_this:JObject,path:JString,
)->jni::sys::jlongArray{
    let Some(path)=java_string(&mut env,&path) else{return std::ptr::null_mut();};
    let Some(stamp)=dex_index::file_identity(path.as_ref()) else{return std::ptr::null_mut();};
    let Ok(out)=env.new_long_array(7) else{return std::ptr::null_mut();};
    if env.set_long_array_region(&out,0,&stamp).is_err(){return std::ptr::null_mut();}
    out.into_raw()
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_moveInventoryVersion(
    _env: JNIEnv, _this: JObject,
)->jint{1}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_captureMoveInventory(
    mut env:JNIEnv,_this:JObject,path:JString,active:JObject,
)->jbyteArray{
    let Some(path)=java_string(&mut env,&path) else{return null_bytes();};
    let Ok(class)=env.get_object_class(&active) else{return null_bytes();};
    let Ok(check)=env.get_method_id(&class,"run","()V") else{return null_bytes();};
    let result=move_inventory::capture(path.as_ref(),||{
        unsafe{env.call_method_unchecked(&active,check,ReturnType::Primitive(Primitive::Void),&[])}
            .map(|_|()).map_err(|_|io::ErrorKind::Interrupted.into())
    });
    if env.exception_check().unwrap_or(true){return null_bytes();}
    match result {Ok(b)=>to_java(&mut env,&b),Err(_)=>null_bytes()}
}
#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_removeMoveInventory(
    mut env:JNIEnv,_this:JObject,path:JString,packet:JByteArray,verify:JObject,
)->jboolean{
    let Some(path)=java_string(&mut env,&path) else{return JNI_FALSE;};
    if !matches!(env.get_array_length(&packet),Ok(1..=16_777_216)){return JNI_FALSE;}
    let Ok(packet)=env.convert_byte_array(&packet) else{return JNI_FALSE;};
    let Ok(class)=env.get_object_class(&verify) else{return JNI_FALSE;};
    let Ok(test)=env.get_method_id(&class,"test","(Ljava/lang/Object;)Z") else{return JNI_FALSE;};
    let result=move_inventory::remove(path.as_ref(),&packet,|rel|{
        let value=env.new_string(rel).map_err(|_|io::ErrorKind::Interrupted)?;
        let obj=JObject::from(value);
        let ok=unsafe{env.call_method_unchecked(&verify,test,ReturnType::Primitive(Primitive::Boolean),&[JValue::Object(&obj).as_jni()])}
            .and_then(|v|v.z());
        let _=env.delete_local_ref(obj);
        ok.map_err(|_|io::ErrorKind::Interrupted.into())
    });
    if result.is_ok(){JNI_TRUE}else{JNI_FALSE}
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_vaultIndexVersion(
    _env:JNIEnv,_this:JObject,
)->jint{1}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_vaultIndexCodec(
    mut env:JNIEnv,_this:JObject,data:JByteArray,to_disk:jboolean,
)->jbyteArray{
    if !matches!(env.get_array_length(&data),Ok(0..=16_777_216)){return null_bytes();}
    let Ok(data)=env.convert_byte_array(&data) else{return null_bytes();};
    let data=zeroize::Zeroizing::new(data);
    let Some(out)=vault_index::transcode(&data,to_disk!=0) else{return null_bytes();};
    let out=zeroize::Zeroizing::new(out);
    to_java(&mut env,&out)
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_vaultCommitVersion(
    _env:JNIEnv,_this:JObject,
)->jint{1}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_vaultCommit(
    mut env:JNIEnv,_this:JObject,dir:JString,kind:jint,data:JByteArray,expected:JByteArray,token:JString,
)->jint{
    let Some(dir)=java_string(&mut env,&dir)else{return 1;};
    let Some(token)=java_string(&mut env,&token)else{return 1;};
    if !matches!(env.get_array_length(&data),Ok(1..=16_777_280))||
        !matches!(env.get_array_length(&expected),Ok(0|32)){return 1;}
    let Ok(data)=env.convert_byte_array(&data)else{return 1;};
    let Ok(expected)=env.convert_byte_array(&expected)else{return 1;};
    let data=zeroize::Zeroizing::new(data);
    match vault_commit::commit(dir.as_ref(),kind,&data,&expected,&token){
        Ok(vault_commit::Outcome::Durable)=>0,
        Ok(vault_commit::Outcome::Published)=>2,
        Err(_)=>1,
    }
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_apkBundle(
    mut env:JNIEnv,_this:JObject,path:JString,entry:JString,manifest:jboolean,
)->jbyteArray{
    let Some(path)=java_string(&mut env,&path)else{return null_bytes();};
    let Some(entry)=java_string(&mut env,&entry)else{return null_bytes();};
    if entry.len()>4096{return null_bytes();}
    match apk_bundle::read(path.as_ref(),(manifest!=0).then_some(entry.as_str())){
        Ok(data)=>to_java(&mut env,&data),Err(_)=>null_bytes()
    }
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_vaultBlobPublish(
    mut env:JNIEnv,_this:JObject,dir:JString,name:JString,
)->jint{
    let Some(dir)=java_string(&mut env,&dir)else{return 1;};
    let Some(name)=java_string(&mut env,&name)else{return 1;};
    match vault_commit::publish_blob(dir.as_ref(),&name){
        Ok(vault_commit::Outcome::Durable)=>0,
        Ok(vault_commit::Outcome::Published)=>2,
        Err(_)=>1,
    }
}
