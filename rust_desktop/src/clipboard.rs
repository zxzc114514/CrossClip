use std::ffi::OsStr;
use std::os::windows::ffi::OsStrExt;
use std::ptr::null_mut;
use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use std::sync::Mutex;
use windows_sys::Win32::Foundation::*;
use windows_sys::Win32::System::DataExchange::*;
use windows_sys::Win32::System::Memory::*;

const CF_UNICODETEXT: u32 = 13;

static LAST_TEXT_HASH: Mutex<String> = Mutex::new(String::new());
static WRITE_MUTEX: Mutex<()> = Mutex::new(());
static IS_UPDATING_SELF: AtomicBool = AtomicBool::new(false);
static LAST_CLIP_SEQ: AtomicU32 = AtomicU32::new(0);

enum ClipboardReadResult {
    Text(String),
    NotText,
    BusyOrError,
}

fn should_skip_poll(seq: u32, last_seq: u32) -> bool {
    seq != 0 && seq == last_seq
}

fn to_wide(s: &str) -> Vec<u16> {
    OsStr::new(s).encode_wide().chain(Some(0)).collect()
}

unsafe fn set_dword_clipboard_format(format_name: &str, value: u32) {
    let wide = to_wide(format_name);
    let fmt_id = RegisterClipboardFormatW(wide.as_ptr());
    if fmt_id == 0 {
        return;
    }
    let h_mem = GlobalAlloc(GMEM_MOVEABLE, std::mem::size_of::<u32>());
    if h_mem.is_null() {
        return;
    }
    let ptr = GlobalLock(h_mem) as *mut u32;
    if !ptr.is_null() {
        *ptr = value;
        GlobalUnlock(h_mem);
        if SetClipboardData(fmt_id, h_mem as HANDLE).is_null() {
            GlobalFree(h_mem);
        }
    } else {
        GlobalFree(h_mem);
    }
}

fn set_clipboard_internal(text: &str, sensitive: bool) -> bool {
    let _write_guard = WRITE_MUTEX.lock().unwrap();
    IS_UPDATING_SELF.store(true, Ordering::SeqCst);

    let wide = to_wide(text);
    let bytes_len = wide.len() * 2;

    let mut opened = false;
    for retry in 0..4 {
        unsafe {
            if OpenClipboard(null_mut()) != 0 {
                opened = true;
                break;
            }
        }
        std::thread::sleep(std::time::Duration::from_millis(30 + retry * 20));
    }

    if !opened {
        IS_UPDATING_SELF.store(false, Ordering::SeqCst);
        return false;
    }

    let mut success = false;
    unsafe {
        EmptyClipboard();

        let h_mem = GlobalAlloc(GMEM_MOVEABLE, bytes_len);
        if !h_mem.is_null() {
            let ptr = GlobalLock(h_mem) as *mut u16;
            if !ptr.is_null() {
                std::ptr::copy_nonoverlapping(wide.as_ptr(), ptr, wide.len());
                GlobalUnlock(h_mem);
                if !SetClipboardData(CF_UNICODETEXT, h_mem as HANDLE).is_null() {
                    success = true;
                } else {
                    GlobalFree(h_mem);
                }
            } else {
                GlobalFree(h_mem);
            }
        }

        if success && sensitive {
            // 通知 Windows 剪贴板历史 (Win+V) 与云同步排除本条敏感配对链接
            set_dword_clipboard_format("ExcludeClipboardContentFromMonitorProcessing", 1);
            set_dword_clipboard_format("CanIncludeInClipboardHistory", 0);
            set_dword_clipboard_format("CanUploadToCloudClipboard", 0);
        }

        CloseClipboard();
    }

    if success {
        let hash = crate::crypto::compute_hash(text);
        let mut last = LAST_TEXT_HASH.lock().unwrap();
        *last = hash;
    }

    IS_UPDATING_SELF.store(false, Ordering::SeqCst);
    success
}

pub fn set_clipboard_text(text: &str) -> bool {
    set_clipboard_internal(text, false)
}

/// 写入敏感文本（如含 256-bit 主密钥的配对链接）：不进 Windows 剪贴板历史，30 秒后若未变更则自动清空
pub fn set_sensitive_clipboard_text(text: &str) -> bool {
    let ok = set_clipboard_internal(text, true);
    if ok {
        let expected_hash = crate::crypto::compute_hash(text);
        std::thread::spawn(move || {
            std::thread::sleep(std::time::Duration::from_secs(30));
            if let Some(current) = get_clipboard_text() {
                if crate::crypto::compute_hash(&current) == expected_hash {
                    let _write_guard = WRITE_MUTEX.lock().unwrap();
                    IS_UPDATING_SELF.store(true, Ordering::SeqCst);
                    unsafe {
                        if OpenClipboard(null_mut()) != 0 {
                            EmptyClipboard();
                            CloseClipboard();
                        }
                    }
                    IS_UPDATING_SELF.store(false, Ordering::SeqCst);
                }
            }
        });
    }
    ok
}

fn read_clipboard_text_inner() -> ClipboardReadResult {
    let mut opened = false;
    for retry in 0..5 {
        unsafe {
            if OpenClipboard(null_mut()) != 0 {
                opened = true;
                break;
            }
        }
        std::thread::sleep(std::time::Duration::from_millis(10 + retry * 10));
    }

    if !opened {
        return ClipboardReadResult::BusyOrError;
    }

    unsafe {
        let h_data = GetClipboardData(CF_UNICODETEXT);
        if h_data.is_null() {
            CloseClipboard();
            return ClipboardReadResult::NotText;
        }

        let max_bytes = GlobalSize(h_data as HGLOBAL);
        if max_bytes == 0 {
            CloseClipboard();
            return ClipboardReadResult::NotText;
        }
        let max_words = (max_bytes as usize) / 2;

        let ptr = GlobalLock(h_data as HGLOBAL) as *const u16;
        if ptr.is_null() {
            CloseClipboard();
            return ClipboardReadResult::BusyOrError;
        }

        let mut len = 0;
        while len < max_words && *ptr.add(len) != 0 {
            len += 1;
        }

        let slice = std::slice::from_raw_parts(ptr, len);
        let result = String::from_utf16_lossy(slice);

        GlobalUnlock(h_data as HGLOBAL);
        CloseClipboard();
        ClipboardReadResult::Text(result)
    }
}

pub fn get_clipboard_text() -> Option<String> {
    match read_clipboard_text_inner() {
        ClipboardReadResult::Text(text) => Some(text),
        ClipboardReadResult::NotText | ClipboardReadResult::BusyOrError => None,
    }
}

/// 供兜底轮询使用的无锁序列号检查：序列号非 0 且未变化时跳过 OpenClipboard
pub fn poll_clipboard_if_changed() -> Option<String> {
    let seq = unsafe { GetClipboardSequenceNumber() };
    if should_skip_poll(seq, LAST_CLIP_SEQ.load(Ordering::SeqCst)) {
        return None;
    }
    on_clipboard_updated()
}

pub fn on_clipboard_updated() -> Option<String> {
    if IS_UPDATING_SELF.load(Ordering::SeqCst) {
        return None;
    }

    let seq_before = unsafe { GetClipboardSequenceNumber() };
    let text = match read_clipboard_text_inner() {
        ClipboardReadResult::Text(text) => {
            if seq_before != 0 {
                LAST_CLIP_SEQ.store(seq_before, Ordering::SeqCst);
            }
            text
        }
        ClipboardReadResult::NotText => {
            if seq_before != 0 {
                LAST_CLIP_SEQ.store(seq_before, Ordering::SeqCst);
            }
            return None;
        }
        // OpenClipboard 重试全部失败或锁定异常时绝不推进 LAST_CLIP_SEQ，确保下次兜底重试
        ClipboardReadResult::BusyOrError => return None,
    };

    if text.trim().is_empty() {
        return None;
    }
    // 绝不把本机复制的配对链接向外同步
    if text.trim().starts_with("crossclip://pair?") {
        return None;
    }
    let hash = crate::crypto::compute_hash(&text);
    let mut last = LAST_TEXT_HASH.lock().unwrap();
    if *last != hash {
        *last = hash;
        return Some(text);
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn poll_skip_logic_handles_zero_and_matching_seq() {
        assert!(!should_skip_poll(0, 0));
        assert!(!should_skip_poll(0, 42));
        assert!(!should_skip_poll(43, 42));
        assert!(should_skip_poll(42, 42));
    }
}
