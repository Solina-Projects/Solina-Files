//! The existing format decoders own the archive. Rust borrows one bounded
//! InputStream per entry and requests at most one block at a time.
use crate::{content, java_string, name_match::NameMatch, null_bytes, to_java};
use jni::objects::{JByteArray, JObject, JString, JValue};
use jni::sys::{jboolean, jbyteArray, jint, jlong};
use jni::JNIEnv;
use std::io::{self, Read};

struct Entry<'a, 'local> {
    env: &'a mut JNIEnv<'local>,
    stream: JObject<'local>,
    buffer: JByteArray<'local>,
    remaining: usize,
}

impl Read for Entry<'_, '_> {
    fn read(&mut self, out: &mut [u8]) -> io::Result<usize> {
        let size = out.len().min(self.remaining).min(32768);
        if size == 0 {
            return Ok(0);
        }
        let count = self
            .env
            .call_method(
                &self.stream,
                "read",
                "([BII)I",
                &[
                    JValue::Object(&self.buffer),
                    JValue::Int(0),
                    JValue::Int(size as i32),
                ],
            )
            .and_then(|v| v.i())
            .map_err(io::Error::other)?;
        if count == -1 {
            return Ok(0);
        }
        if count <= 0 || count as usize > size {
            return Err(io::ErrorKind::InvalidData.into());
        }
        let n = count as usize;
        let mut bytes = [0i8; 32768];
        self.env
            .get_byte_array_region(&self.buffer, 0, &mut bytes[..n])
            .map_err(io::Error::other)?;
        for (dst, src) in out[..n].iter_mut().zip(&bytes[..n]) {
            *dst = *src as u8;
        }
        self.remaining -= n;
        Ok(n)
    }
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_findArchiveText<'a>(
    mut env: JNIEnv<'a>,
    _this: JObject<'a>,
    stream: JObject<'a>,
    pattern: JString<'a>,
    sensitive: jboolean,
    regex: jboolean,
    limit: jint,
    token: jlong,
) -> jbyteArray {
    let Some(text) = java_string(&mut env, &pattern) else {
        return null_bytes();
    };
    let Ok(buffer) = env.new_byte_array(32768) else {
        return null_bytes();
    };
    let input = Entry {
        env: &mut env,
        stream,
        buffer,
        remaining: 8 * 1024 * 1024,
    };
    match content::scan_lines(
        input,
        &text,
        sensitive != 0,
        regex != 0,
        limit.max(1) as usize,
        token,
        5000,
    ) {
        Ok(Some(bytes)) => to_java(&mut env, &bytes),
        Err(e)
            if e.kind() == io::ErrorKind::Interrupted
                && crate::cancellation::is_cancelled(token) =>
        {
            to_java(&mut env, &[1])
        }
        _ => null_bytes(),
    }
}

#[no_mangle]
pub extern "system" fn Java_ir_solina_files_core_nativebridge_NativeBridge_matchArchivePath(
    mut env: JNIEnv,
    _this: JObject,
    path: JString,
    pattern: JString,
    flags: jint,
    sensitive: jboolean,
) -> jint {
    let Some(path) = java_string(&mut env, &path) else {
        return -1;
    };
    let Some(pattern) = java_string(&mut env, &pattern) else {
        return -1;
    };
    let Some(matcher) = NameMatch::compile(&pattern, flags as i64, sensitive != 0) else {
        return -1;
    };
    let name = path.rsplit('/').next().unwrap_or(&path);
    match (matcher.matches(name), matcher.matches(&path)) {
        (Some(true), _) | (_, Some(true)) => 1,
        (Some(false), Some(false)) => 0,
        _ => -1,
    }
}
