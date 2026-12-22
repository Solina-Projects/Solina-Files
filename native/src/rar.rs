use std::ffi::CString;
use std::os::raw::c_int;
use std::sync::Mutex;

use libc::wchar_t;
use unrar_sys as sys;
use zeroize::Zeroize;
const MAX_ENTRIES: usize = 50_000;
const MAX_FILE: u64 = 4 << 30;
const MAX_TOTAL: u64 = 8 << 30;
const MAX_DICT_KIB: u32 = 128 * 1024;
const LIMIT: i32 = 25;

static LOCK: Mutex<()> = Mutex::new(());

pub const CANCELLED: i32 = 100;
pub const SINK_ERROR: i32 = 101;
pub const BAD_PATH: i32 = 102;

pub const FLAG_DIRECTORY: u32 = sys::RHDF_DIRECTORY;
pub const FLAG_LINK: u32 = 0x1000;

#[derive(Debug, Clone, PartialEq)]
pub struct Header {
    pub name: String,
    pub flags: u32,
    pub size: u64,
    pub packed: u64,
    pub mtime_ms: i64,
    pub crc: u32,
}

impl Header {
    pub fn is_dir(&self) -> bool {
        self.flags & FLAG_DIRECTORY != 0
    }
    pub fn is_link(&self) -> bool {
        self.flags & FLAG_LINK != 0
    }
}

pub trait Sink {
    fn begin(&mut self, header: &Header) -> Result<bool, ()>;
    fn data(&mut self, bytes: &[u8]) -> Result<bool, ()>;
    fn end(&mut self, ok: bool) -> Result<(), ()>;
    fn directory(&mut self, _header: &Header) -> Result<(), ()> { Ok(()) }
    fn checkpoint(&mut self) -> Result<(), ()> { Ok(()) }
}

struct Ctx<'a> {
    password: Option<Vec<wchar_t>>,
    sink: Option<*mut (dyn Sink + 'a)>,
    stop: i32,
    left: u64,
}

impl Ctx<'_> {
    fn new(password: Option<&str>) -> Self {
        Ctx { password: password.map(|p| p.chars().map(|c| c as wchar_t).collect()), sink: None, stop: 0, left: 0 }
    }
}

impl Drop for Ctx<'_> {
    fn drop(&mut self) { if let Some(pw) = self.password.as_mut() { pw.zeroize(); } }
}

extern "C" fn callback(msg: sys::UINT, user: sys::LPARAM, p1: sys::LPARAM, p2: sys::LPARAM) -> c_int {
    let ctx = unsafe { &mut *(user as *mut Ctx) };
    match msg {
        sys::UCM_NEEDPASSWORDW => {
            let Some(pw) = ctx.password.as_ref() else { return -1 };
            let cap = p2 as usize;
            if p1 == 0 || pw.len() + 1 > cap {
                return -1;
            }
            unsafe {
                let buf = p1 as *mut wchar_t;
                std::ptr::copy_nonoverlapping(pw.as_ptr(), buf, pw.len());
                *buf.add(pw.len()) = 0;
            }
            1
        }
        sys::UCM_NEEDPASSWORD => -1,
        sys::UCM_CHANGEVOLUMEW | sys::UCM_CHANGEVOLUME => {
            if p2 == sys::RAR_VOL_NOTIFY {
                1
            } else {
                ctx.stop = sys::ERAR_EOPEN;
                -1
            }
        }
        sys::UCM_PROCESSDATA => {
            let Some(sink) = ctx.sink else { return 1 };
            if p1 == 0 || p2 <= 0 {
                return 1;
            }
            let Some(left) = ctx.left.checked_sub(p2 as u64) else { ctx.stop = sys::ERAR_BAD_DATA; return -1 };
            ctx.left = left;
            let bytes = unsafe { std::slice::from_raw_parts(p1 as *const u8, p2 as usize) };
            match unsafe { (*sink).data(bytes) } {
                Ok(true) => 1,
                Ok(false) => {
                    ctx.stop = CANCELLED;
                    -1
                }
                Err(()) => {
                    ctx.stop = SINK_ERROR;
                    -1
                }
            }
        }
        _ => 0,
    }
}

fn wide(s: &str) -> Vec<wchar_t> {
    s.chars().map(|c| c as wchar_t).chain(std::iter::once(0)).collect()
}

fn from_wide(w: &[wchar_t]) -> String {
    w.iter()
        .take_while(|&&c| c != 0)
        .map(|&c| char::from_u32(c as u32).unwrap_or('\u{FFFD}'))
        .collect()
}

struct Archive(*const sys::Handle);

impl Drop for Archive {
    fn drop(&mut self) {
        unsafe { sys::RARCloseArchive(self.0) };
    }
}

fn open(path: &str, mode: u32, ctx: *mut Ctx) -> Result<(Archive, u32), i32> {
    let narrow = CString::new(path).map_err(|_| BAD_PATH)?;
    let name_w = wide(path);
    let mut data = sys::OpenArchiveDataEx {
        archive_name: narrow.as_ptr(),
        archive_name_w: name_w.as_ptr(),
        open_mode: mode,
        open_result: 0,
        comment_buffer: std::ptr::null_mut(),
        comment_buffer_size: 0,
        comment_size: 0,
        comment_state: 0,
        flags: 0,
        callback: Some(callback),
        user_data: ctx as sys::LPARAM,
        op_flags: 0,
        comment_buffer_w: std::ptr::null_mut(),
        reserved: [0; 25],
    };
    let handle = unsafe { sys::RAROpenArchiveEx(&mut data as *mut sys::OpenArchiveDataEx) };
    if handle.is_null() || data.open_result != 0 {
        if !handle.is_null() {
            drop(Archive(handle));
        }
        return Err(if data.open_result != 0 { data.open_result as i32 } else { sys::ERAR_EOPEN });
    }
    Ok((Archive(handle), data.flags))
}

fn new_header() -> Box<sys::HeaderDataEx> {
    Box::new(unsafe { std::mem::zeroed() })
}

const HOST_UNIX: u32 = 3;
const S_IFMT: u32 = 0o170000;


fn header(h: &sys::HeaderDataEx) -> Header {
    let mut flags = h.flags & (sys::RHDF_ENCRYPTED | sys::RHDF_DIRECTORY | sys::RHDF_SOLID | sys::RHDF_SPLITBEFORE | sys::RHDF_SPLITAFTER);
    if h.redir_type != 0 || (h.host_os == HOST_UNIX && !matches!(h.file_attr & S_IFMT, 0 | 0o100000 | 0o040000)) {
        flags |= FLAG_LINK;
    }
    let filetime = (h.mtime_high as u64) << 32 | h.mtime_low as u64;
    let mtime_ms = if filetime != 0 {
        (filetime / 10_000) as i64 - 11_644_473_600_000
    } else {
        dos_time_ms(h.file_time)
    };
    Header {
        name: from_wide(&h.filename_w),
        flags,
        size: (h.unp_size_high as u64) << 32 | h.unp_size as u64,
        packed: (h.pack_size_high as u64) << 32 | h.pack_size as u64,
        mtime_ms,
        crc: h.file_crc,
    }
}

fn dos_time_ms(t: u32) -> i64 {
    if t == 0 {
        return 0;
    }
    let (sec, min, hour) = ((t & 0x1F) * 2, (t >> 5) & 0x3F, (t >> 11) & 0x1F);
    let (day, month, year) = ((t >> 16) & 0x1F, (t >> 21) & 0x0F, ((t >> 25) & 0x7F) + 1980);
    days_from_civil(year as i64, month.max(1) as i64, day.max(1) as i64) * 86_400_000
        + (hour as i64 * 3600 + min as i64 * 60 + sec as i64) * 1000
}

fn days_from_civil(y: i64, m: i64, d: i64) -> i64 {
    let y = if m <= 2 { y - 1 } else { y };
    let era = if y >= 0 { y } else { y - 399 } / 400;
    let yoe = y - era * 400;
    let doy = (153 * (if m > 2 { m - 3 } else { m + 9 }) + 2) / 5 + d - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    era * 146_097 + doe - 719_468
}

pub fn list(path: &str, password: Option<&str>) -> Result<(u32, Vec<Header>), i32> {
    let _guard = LOCK.lock().unwrap_or_else(|e| e.into_inner());
    let mut ctx = Ctx::new(password);
    let (archive, flags) = open(path, sys::RAR_OM_LIST, &mut ctx)?;
    let mut out = Vec::new();
    let mut names = 0usize;
    let mut hd = new_header();
    loop {
        let r = unsafe { sys::RARReadHeaderEx(archive.0, &mut *hd as *mut sys::HeaderDataEx) };
        if r == sys::ERAR_END_ARCHIVE {
            return if out.is_empty() { Err(sys::ERAR_BAD_DATA) } else { Ok((flags, out)) };
        }
        if r != sys::ERAR_SUCCESS {
            return Err(r);
        }
        let h = header(&hd);
        names = names.saturating_add(h.name.len());
        if out.len() >= MAX_ENTRIES || names > 4_000_000 || h.name.len() > 4096 || hd.dict_size > MAX_DICT_KIB { return Err(LIMIT); }
        if out.is_empty() && hd.flags & sys::RHDF_SPLITBEFORE != 0 { return Err(sys::ERAR_EOPEN); }
        out.push(h);
        let r = unsafe { sys::RARProcessFileW(archive.0, sys::RAR_SKIP, std::ptr::null(), std::ptr::null()) };
        if r != sys::ERAR_SUCCESS {
            return Err(r);
        }
    }
}

pub fn extract(path: &str, password: Option<&str>, sink: &mut dyn Sink) -> i32 {
    let _guard = LOCK.lock().unwrap_or_else(|e| e.into_inner());
    let mut ctx = Ctx::new(password);
    let ctx_ptr: *mut Ctx = &mut ctx;
    let (archive, _) = match open(path, sys::RAR_OM_EXTRACT, ctx_ptr) {
        Ok(a) => a,
        Err(e) => return e,
    };
    let mut hd = new_header();
    let mut count = 0;
    let mut names = 0usize;
    let mut total = 0u64;
    loop {
        let r = unsafe { sys::RARReadHeaderEx(archive.0, &mut *hd as *mut sys::HeaderDataEx) };
        if r == sys::ERAR_END_ARCHIVE {
            return if count == 0 { sys::ERAR_BAD_DATA } else { 0 };
        }
        if r != sys::ERAR_SUCCESS {
            return r;
        }
        let h = header(&hd);
        if count == 0 && hd.flags & sys::RHDF_SPLITBEFORE != 0 { return sys::ERAR_EOPEN; }
        count += 1;
        names = names.saturating_add(h.name.len());
        if count > MAX_ENTRIES || names > 4_000_000 || h.name.len() > 4096 || hd.dict_size > MAX_DICT_KIB { return LIMIT; }
        if sink.checkpoint().is_err() { return SINK_ERROR; }
        if h.is_dir() && !h.is_link() && sink.directory(&h).is_err() { return SINK_ERROR; }
        let regular = !h.is_dir() && !h.is_link();
        if regular {
            total = total.saturating_add(h.size);
            if h.size > MAX_FILE || total > MAX_TOTAL { return LIMIT; }
        }
        let want = if h.is_dir() || h.is_link() {
            false
        } else {
            match sink.begin(&h) {
                Ok(w) => w,
                Err(()) => return SINK_ERROR,
            }
        };
        unsafe {
            (*ctx_ptr).sink = if want { Some(&mut *sink as *mut (dyn Sink + '_)) } else { None };
            (*ctx_ptr).left = h.size;
        };
        let op = if want { sys::RAR_TEST } else { sys::RAR_SKIP };
        let r = unsafe { sys::RARProcessFileW(archive.0, op, std::ptr::null(), std::ptr::null()) };
        let stop = unsafe {
            (*ctx_ptr).sink = None;
            if want && r == sys::ERAR_SUCCESS && (*ctx_ptr).left != 0 && (*ctx_ptr).stop == 0 {
                (*ctx_ptr).stop = sys::ERAR_BAD_DATA;
            }
            (*ctx_ptr).stop
        };
        if want {
            if stop == SINK_ERROR {
                return SINK_ERROR;
            }
            if sink.end(r == sys::ERAR_SUCCESS && stop == 0).is_err() {
                return SINK_ERROR;
            }
        }
        if stop != 0 {
            return stop;
        }
        if r != sys::ERAR_SUCCESS {
            return r;
        }
    }
}

/// Bridge the RAR decoder to the same output policy used by ZIP/TAR/7z.
pub fn walk(path: &str, password: Option<&str>, mode: i32,
            mut event: impl FnMut(crate::unpack::Event<'_>) -> Option<bool>) -> i32 {
    use crate::unpack::Event;
    if mode == 0 {
        return match list(path, password) {
            Ok((_, headers)) => {
                for h in headers.iter().filter(|h| !h.is_link()) {
                    let flags = i32::from(h.is_dir()) | (i32::from(h.flags & sys::RHDF_ENCRYPTED != 0) << 1);
                    if event(Event::Header(&h.name, h.size as i64, h.packed as i64, h.mtime_ms, flags)).is_none() {
                        return SINK_ERROR;
                    }
                }
                0
            }
            Err(e) => e,
        };
    }
    struct Adapter<'a, F> { event: &'a mut F }
    impl<F: FnMut(Event<'_>) -> Option<bool>> Sink for Adapter<'_, F> {
        fn begin(&mut self, h: &Header) -> Result<bool, ()> {
            (self.event)(Event::Header(&h.name, h.size as i64, h.packed as i64, h.mtime_ms, 0)).ok_or(())
        }
        fn directory(&mut self, h: &Header) -> Result<(), ()> {
            (self.event)(Event::Header(&h.name, 0, h.packed as i64, h.mtime_ms, 1)).ok_or(())?;
            Ok(())
        }
        fn data(&mut self, bytes: &[u8]) -> Result<bool, ()> {
            for chunk in bytes.chunks(65536) { (self.event)(Event::Data(chunk)).ok_or(())?; }
            Ok(true)
        }
        fn checkpoint(&mut self) -> Result<(), ()> {
            (self.event)(Event::Check).ok_or(())?;
            Ok(())
        }
        fn end(&mut self, ok: bool) -> Result<(), ()> {
            if ok { (self.event)(Event::End).ok_or(())?; }
            Ok(())
        }
    }
    if mode != 1 && mode != 2 { return BAD_PATH; }
    extract(path, password, &mut Adapter { event: &mut event })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::path::PathBuf;

    fn fixture(name: &str) -> String {
        static FIXTURES: std::sync::OnceLock<PathBuf> = std::sync::OnceLock::new();
        let dir = FIXTURES.get_or_init(|| {
            let from = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/rar");
            let to = std::env::temp_dir().join(format!("solina-rar-fixtures-{}", std::process::id()));
            std::fs::create_dir_all(&to).unwrap();
            for entry in std::fs::read_dir(from).unwrap() {
                let p = entry.unwrap().path();
                if p.extension().and_then(|e| e.to_str()) != Some("hex") { continue; }
                let s = std::fs::read_to_string(&p).unwrap();
                let text: String = s.chars().filter(|c| !c.is_whitespace()).collect();
                let data: Vec<u8> = (0..text.len()).step_by(2).map(|i| u8::from_str_radix(&text[i..i+2],16).unwrap()).collect();
                std::fs::write(to.join(p.file_stem().unwrap()), data).unwrap();
            }
            to
        });
        dir.join(name).to_string_lossy().into_owned()
    }

    struct Collect {
        files: Vec<(String, Vec<u8>, bool)>,
        current: Option<(String, Vec<u8>)>,
        only: Option<String>,
        stop_after: Option<usize>,
    }

    impl Collect {
        fn new() -> Self {
            Collect { files: vec![], current: None, only: None, stop_after: None }
        }
    }

    impl Sink for Collect {
        fn begin(&mut self, h: &Header) -> Result<bool, ()> {
            if self.only.as_deref().is_some_and(|o| o != h.name) {
                return Ok(false);
            }
            self.current = Some((h.name.clone(), vec![]));
            Ok(true)
        }
        fn data(&mut self, bytes: &[u8]) -> Result<bool, ()> {
            let cur = self.current.as_mut().unwrap();
            cur.1.extend_from_slice(bytes);
            Ok(self.stop_after.map_or(true, |n| cur.1.len() < n))
        }
        fn end(&mut self, ok: bool) -> Result<(), ()> {
            let (name, data) = self.current.take().unwrap();
            self.files.push((name, data, ok));
            Ok(())
        }
    }

    #[test]
    fn lists_and_extracts_rar4_and_rar5() {
        let (_, entries) = list(&fixture("test_read_format_rar.rar"), None).unwrap();
        let names: Vec<_> = entries.iter().map(|e| e.name.as_str()).collect();
        assert!(names.contains(&"test.txt") && names.contains(&"testdir/test.txt"), "{names:?}");
        assert!(entries.iter().any(|e| e.name == "testlink" && e.is_link()));
        assert!(entries.iter().any(|e| e.name == "testemptydir" && e.is_dir()));

        let mut c = Collect::new();
        assert_eq!(extract(&fixture("test_read_format_rar.rar"), None, &mut c), 0);
        let txt = c.files.iter().find(|f| f.0 == "test.txt").unwrap();
        assert_eq!(txt.1, b"test text document\r\n");
        assert!(txt.2);
        assert!(c.files.iter().all(|f| f.0 != "testlink"), "links are never extracted");

        let mut c = Collect::new();
        assert_eq!(extract(&fixture("test_read_format_rar5_stored.rar"), None, &mut c), 0);
        assert_eq!(c.files, vec![("helloworld.txt".to_string(), b"hello libarchive test suite!\n".to_vec(), true)]);
    }

    #[test]
    fn passwords_missing_wrong_and_right() {
        let enc = fixture("test_read_format_rar5_encrypted.rar");
        let mut c = Collect::new();
        assert_eq!(extract(&enc, None, &mut c), sys::ERAR_MISSING_PASSWORD);
        let mut c = Collect::new();
        assert_eq!(extract(&enc, Some("nope"), &mut c), sys::ERAR_BAD_PASSWORD);
        let mut c = Collect::new();
        c.only = Some("b.txt".into());
        assert_eq!(extract(&enc, Some("password"), &mut c), 0);
        assert_eq!(c.files[0].1, b"This is from b.txt");
        let hp = fixture("test_read_format_rar5_encrypted_filenames.rar");
        assert!(list(&hp, None).is_err());
        let (flags, entries) = list(&hp, Some("password")).unwrap();
        assert!(flags & sys::ROADF_ENCHEADERS != 0);
        assert_eq!(entries.len(), 4);
        let mut c = Collect::new();
        assert_eq!(extract(&hp, Some("password"), &mut c), 0);
        assert!(c.files.iter().all(|f| f.2));
    }

    #[test]
    fn truncated_and_missing_volume_fail() {
        let root = std::env::temp_dir().join(format!("solina-rar-missing-{}", std::process::id()));
        std::fs::create_dir_all(&root).unwrap();
        let name = "test_rar_multivolume_single_file.part1.rar";
        let file = root.join(name);
        std::fs::copy(fixture(name), &file).unwrap();
        let mut c = Collect::new();
        assert_ne!(extract(&file.to_string_lossy(), None, &mut c), 0);
        assert!(c.files.iter().all(|f| !f.2));
        let broken = root.join("broken.rar");
        let mut bytes = std::fs::read(fixture("test_read_format_rar5_stored.rar")).unwrap();
        bytes.truncate(bytes.len() - 12);
        std::fs::write(&broken, &bytes).unwrap();
        assert_ne!(extract(&broken.to_string_lossy(), None, &mut Collect::new()), 0);
        std::fs::write(&broken, &bytes[..bytes.len() / 2]).unwrap();
        assert_ne!(extract(&broken.to_string_lossy(), None, &mut Collect::new()), 0);
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn volumes_are_followed_from_the_first_part() {
        let mut c = Collect::new();
        assert_eq!(extract(&fixture("test_rar_multivolume_single_file.part1.rar"), None, &mut c), 0);
        assert_eq!(c.files.len(), 1);
        assert_eq!(c.files[0].1.len(), 20111);
        assert_eq!(crc32fast::hash(&c.files[0].1), 0x5e05a663);
    }

    #[test]
    fn the_sink_can_cancel() {
        let mut c = Collect::new();
        c.stop_after = Some(1);
        assert_eq!(extract(&fixture("test_read_format_rar5_multiple_files.rar"), None, &mut c), CANCELLED);
    }

    #[test]
    fn not_a_rar_is_reported() {
        let p = std::env::temp_dir().join("solina-not-a-rar.rar");
        std::fs::write(&p, b"definitely not RAR").unwrap();
        assert!(list(&p.to_string_lossy(), None).is_err());
        assert_eq!(dos_time_ms(0), 0);
        let dos = ((2020 - 1980) << 25) | (1 << 21) | (2 << 16) | (3 << 11) | (4 << 5) | 3;
        assert_eq!(dos_time_ms(dos), 1_577_934_246_000);
    }
}
