use qrcode::{Color, EcLevel, QrCode};
use std::ffi::OsStr;
use std::os::windows::ffi::OsStrExt;
use std::ptr::null_mut;
use std::sync::Mutex;
use windows_sys::Win32::Foundation::*;
use windows_sys::Win32::Graphics::Gdi::*;
use windows_sys::Win32::UI::WindowsAndMessaging::*;

const CLIENT_WIDTH: i32 = 400;
const CLIENT_HEIGHT: i32 = 520;
const ID_BTN_COPY_URI: usize = 2001;
const ID_BTN_ROTATE_KEY: usize = 2002;
const VK_ESCAPE_KEY: WPARAM = 0x1B;
const WM_QUERYENDSESSION: u32 = 0x0011;

/// Win32 COLORREF 使用 0x00BBGGRR 字节序
const fn rgb(r: u8, g: u8, b: u8) -> u32 {
    (r as u32) | ((g as u32) << 8) | ((b as u32) << 16)
}

struct QrViewData {
    uri: String,
    fingerprint: String,
    lan_text: String,
    remote_text: String,
    status_hint: String,
    matrix_size: usize,
    modules: Vec<bool>,
}

static QR_HWND: Mutex<isize> = Mutex::new(0);
static QR_BTN_FONT: Mutex<isize> = Mutex::new(0);
static QR_DATA: Mutex<Option<QrViewData>> = Mutex::new(None);
static QR_CLASS_REGISTERED: Mutex<bool> = Mutex::new(false);

fn to_wide(s: &str) -> Vec<u16> {
    OsStr::new(s).encode_wide().chain(Some(0)).collect()
}

fn build_qr_view_data(
    uri: String,
    fingerprint: String,
    lan_text: String,
    remote_text: String,
    status_hint: String,
) -> QrViewData {
    // 屏幕扫码使用 EcLevel::L 降低高字节 URI 的码点密度，大幅提高对焦与识别速度
    let (matrix_size, modules) = match QrCode::with_error_correction_level(uri.as_bytes(), EcLevel::L)
    {
        Ok(code) => {
            let width = code.width();
            let bits = code
                .to_colors()
                .into_iter()
                .map(|c| c == Color::Dark)
                .collect();
            (width, bits)
        }
        Err(_) => (0, Vec::new()),
    };

    QrViewData {
        uri,
        fingerprint,
        lan_text,
        remote_text,
        status_hint,
        matrix_size,
        modules,
    }
}

pub fn refresh_qr_data_from_state(status_hint: &str) {
    if let Some((uri, fp, lan, remote)) = crate::build_current_pairing_snapshot() {
        let data = build_qr_view_data(uri, fp, lan, remote, status_hint.to_string());
        *QR_DATA.lock().unwrap() = Some(data);
        let hwnd = *QR_HWND.lock().unwrap() as HWND;
        if !hwnd.is_null() {
            unsafe {
                InvalidateRect(hwnd, null_mut(), 1);
            }
        }
    }
}

pub fn is_qr_window_open() -> bool {
    let hwnd = *QR_HWND.lock().unwrap() as HWND;
    !hwnd.is_null() && unsafe { IsWindow(hwnd) != 0 }
}

pub fn close_if_open() {
    let hwnd = {
        let mut guard = QR_HWND.lock().unwrap();
        let h = *guard;
        *guard = 0;
        h as HWND
    };
    if !hwnd.is_null() {
        unsafe {
            DestroyWindow(hwnd);
        }
    }
}

pub fn show_pairing_qr_window() {
    refresh_qr_data_from_state("使用 CrossClip 安卓端扫码，一次同步 256-bit 密钥");

    unsafe {
        let existing = *QR_HWND.lock().unwrap() as HWND;
        if !existing.is_null() && IsWindow(existing) != 0 {
            ShowWindow(existing, SW_SHOW);
            SetForegroundWindow(existing);
            InvalidateRect(existing, null_mut(), 1);
            return;
        }

        let class_name = to_wide("CrossClipPairingQrWndV2");
        {
            let mut reg = QR_CLASS_REGISTERED.lock().unwrap();
            if !*reg {
                let wnd_class = WNDCLASSEXW {
                    cbSize: std::mem::size_of::<WNDCLASSEXW>() as u32,
                    style: CS_HREDRAW | CS_VREDRAW,
                    lpfnWndProc: Some(qr_wnd_proc),
                    cbClsExtra: 0,
                    cbWndExtra: 0,
                    hInstance: null_mut(),
                    hIcon: null_mut(),
                    hCursor: LoadCursorW(null_mut(), IDC_ARROW),
                    hbrBackground: GetStockObject(WHITE_BRUSH),
                    lpszMenuName: null_mut(),
                    lpszClassName: class_name.as_ptr(),
                    hIconSm: null_mut(),
                };
                RegisterClassExW(&wnd_class);
                *reg = true;
            }
        }

        let style = WS_OVERLAPPED | WS_CAPTION | WS_SYSMENU | WS_VISIBLE;
        let ex_style = WS_EX_TOPMOST;
        let mut rc = RECT {
            left: 0,
            top: 0,
            right: CLIENT_WIDTH,
            bottom: CLIENT_HEIGHT,
        };
        AdjustWindowRectEx(&mut rc, style, 0, ex_style);
        let win_w = rc.right - rc.left;
        let win_h = rc.bottom - rc.top;

        let screen_w = GetSystemMetrics(SM_CXSCREEN);
        let screen_h = GetSystemMetrics(SM_CYSCREEN);
        let x = (screen_w - win_w) / 2;
        let y = (screen_h - win_h) / 2;

        let title = to_wide("CrossClip 扫码配对 (256-bit 加密)");
        let hwnd = CreateWindowExW(
            ex_style,
            class_name.as_ptr(),
            title.as_ptr(),
            style,
            x,
            y,
            win_w,
            win_h,
            null_mut(),
            null_mut(),
            null_mut(),
            null_mut(),
        );

        if hwnd.is_null() {
            return;
        }

        let btn_class = to_wide("BUTTON");
        let copy_label = to_wide("复制配对链接");
        let rotate_label = to_wide("重置密钥");

        let btn_w = 156;
        let btn_gap = 16;
        let left_margin = (CLIENT_WIDTH - (btn_w * 2 + btn_gap)) / 2;
        let btn_y = 458;

        let btn_copy = CreateWindowExW(
            0,
            btn_class.as_ptr(),
            copy_label.as_ptr(),
            WS_TABSTOP | WS_VISIBLE | WS_CHILD | BS_PUSHBUTTON as u32,
            left_margin,
            btn_y,
            btn_w,
            38,
            hwnd,
            ID_BTN_COPY_URI as HMENU,
            null_mut(),
            null_mut(),
        );

        let btn_rotate = CreateWindowExW(
            0,
            btn_class.as_ptr(),
            rotate_label.as_ptr(),
            WS_TABSTOP | WS_VISIBLE | WS_CHILD | BS_PUSHBUTTON as u32,
            left_margin + btn_w + btn_gap,
            btn_y,
            btn_w,
            38,
            hwnd,
            ID_BTN_ROTATE_KEY as HMENU,
            null_mut(),
            null_mut(),
        );

        let font_name = to_wide("Microsoft YaHei UI");
        let hfont = CreateFontW(
            -14,
            0,
            0,
            0,
            FW_NORMAL as i32,
            0,
            0,
            0,
            DEFAULT_CHARSET as u32,
            OUT_DEFAULT_PRECIS as u32,
            CLIP_DEFAULT_PRECIS as u32,
            CLEARTYPE_QUALITY as u32,
            DEFAULT_PITCH as u32,
            font_name.as_ptr(),
        );
        if !hfont.is_null() {
            SendMessageW(btn_copy, WM_SETFONT, hfont as WPARAM, 1);
            SendMessageW(btn_rotate, WM_SETFONT, hfont as WPARAM, 1);
            let mut fg = QR_BTN_FONT.lock().unwrap();
            if *fg != 0 {
                DeleteObject(*fg as HGDIOBJ);
            }
            *fg = hfont as isize;
        }

        *QR_HWND.lock().unwrap() = hwnd as isize;
        ShowWindow(hwnd, SW_SHOW);
        UpdateWindow(hwnd);
        SetForegroundWindow(hwnd);
    }
}

unsafe fn draw_centered_text(
    hdc: HDC,
    text: &str,
    top: i32,
    height: i32,
    width: i32,
    font_size: i32,
    bold: bool,
    color_bgr: u32,
) {
    let font_name = to_wide("Microsoft YaHei UI");
    let hfont = CreateFontW(
        -font_size,
        0,
        0,
        0,
        if bold { FW_SEMIBOLD as i32 } else { FW_NORMAL as i32 },
        0,
        0,
        0,
        DEFAULT_CHARSET as u32,
        OUT_DEFAULT_PRECIS as u32,
        CLIP_DEFAULT_PRECIS as u32,
        CLEARTYPE_QUALITY as u32,
        DEFAULT_PITCH as u32,
        font_name.as_ptr(),
    );
    let old_font = if !hfont.is_null() {
        SelectObject(hdc, hfont)
    } else {
        null_mut()
    };

    SetBkMode(hdc, TRANSPARENT as i32);
    SetTextColor(hdc, color_bgr);
    let mut wide = to_wide(text);
    let mut rc = RECT {
        left: 16,
        top,
        right: width - 16,
        bottom: top + height,
    };
    DrawTextW(
        hdc,
        wide.as_mut_ptr(),
        -1,
        &mut rc,
        DT_CENTER | DT_SINGLELINE | DT_VCENTER | DT_END_ELLIPSIS,
    );

    if !old_font.is_null() {
        SelectObject(hdc, old_font);
    }
    if !hfont.is_null() {
        DeleteObject(hfont);
    }
}

unsafe extern "system" fn qr_wnd_proc(
    hwnd: HWND,
    msg: u32,
    wparam: WPARAM,
    lparam: LPARAM,
) -> LRESULT {
    match msg {
        WM_PAINT => {
            let mut ps: PAINTSTRUCT = std::mem::zeroed();
            let hdc = BeginPaint(hwnd, &mut ps);
            let mut client_rc: RECT = std::mem::zeroed();
            GetClientRect(hwnd, &mut client_rc);
            let w = client_rc.right - client_rc.left;

            let bg_brush = CreateSolidBrush(rgb(0xFA, 0xF9, 0xF5));
            FillRect(hdc, &client_rc, bg_brush);
            DeleteObject(bg_brush);

            let data_opt = QR_DATA.lock().unwrap().as_ref().map(|d| {
                (
                    d.fingerprint.clone(),
                    d.lan_text.clone(),
                    d.remote_text.clone(),
                    d.status_hint.clone(),
                    d.matrix_size,
                    d.modules.clone(),
                )
            });

            if let Some((fp, lan, remote, hint, size, modules)) = data_opt {
                draw_centered_text(
                    hdc,
                    "手机打开 CrossClip 扫码配对",
                    16,
                    28,
                    w,
                    18,
                    true,
                    rgb(0x12, 0x12, 0x11),
                );

                // 高对比度白色二维码卡片（留足 4 模块 Quiet Zone）
                let card_size = 280;
                let card_left = (w - card_size) / 2;
                let card_top = 54;
                let card_rc = RECT {
                    left: card_left,
                    top: card_top,
                    right: card_left + card_size,
                    bottom: card_top + card_size,
                };
                let white_brush = CreateSolidBrush(rgb(0xFF, 0xFF, 0xFF));
                let border_brush = CreateSolidBrush(rgb(0xE5, 0xE2, 0xD9));
                let outer_rc = RECT {
                    left: card_left - 1,
                    top: card_top - 1,
                    right: card_left + card_size + 1,
                    bottom: card_top + card_size + 1,
                };
                FillRect(hdc, &outer_rc, border_brush);
                FillRect(hdc, &card_rc, white_brush);
                DeleteObject(border_brush);
                DeleteObject(white_brush);

                if size > 0 && modules.len() == size * size {
                    let quiet = 4usize;
                    let total_units = size + quiet * 2;
                    let cell = (card_size as usize / total_units).max(1) as i32;
                    let qr_px = cell * (size as i32);
                    let origin_x = card_left + (card_size - qr_px) / 2;
                    let origin_y = card_top + (card_size - qr_px) / 2;

                    let black_brush = CreateSolidBrush(rgb(0x0F, 0x17, 0x2A));
                    for row in 0..size {
                        for col in 0..size {
                            if modules[row * size + col] {
                                let rc = RECT {
                                    left: origin_x + (col as i32) * cell,
                                    top: origin_y + (row as i32) * cell,
                                    right: origin_x + ((col + 1) as i32) * cell,
                                    bottom: origin_y + ((row + 1) as i32) * cell,
                                };
                                FillRect(hdc, &rc, black_brush);
                            }
                        }
                    }
                    DeleteObject(black_brush);
                }

                draw_centered_text(
                    hdc,
                    &format!("密钥指纹: {}  (256-bit AES-GCM)", fp),
                    346,
                    24,
                    w,
                    14,
                    true,
                    rgb(0x0D, 0x7A, 0x53),
                );
                draw_centered_text(
                    hdc,
                    &format!("局域网: {}", lan),
                    374,
                    20,
                    w,
                    13,
                    false,
                    rgb(0x4A, 0x49, 0x45),
                );
                draw_centered_text(
                    hdc,
                    &format!("公网: {}", remote),
                    398,
                    20,
                    w,
                    13,
                    false,
                    rgb(0x4A, 0x49, 0x45),
                );
                draw_centered_text(hdc, &hint, 424, 22, w, 12, false, rgb(0x84, 0x82, 0x7B));
            }

            EndPaint(hwnd, &ps);
            0
        }
        WM_COMMAND => {
            let cmd_id = (wparam & 0xFFFF) as usize;
            if cmd_id == ID_BTN_COPY_URI {
                let uri_opt = QR_DATA.lock().unwrap().as_ref().map(|d| d.uri.clone());
                if let Some(uri) = uri_opt {
                    crate::clipboard::set_sensitive_clipboard_text(&uri);
                    refresh_qr_data_from_state("已安全复制配对链接（不进历史，30秒后自动清除）");
                }
            } else if cmd_id == ID_BTN_ROTATE_KEY {
                crate::rotate_key_from_ui();
                refresh_qr_data_from_state("密钥已重置，旧设备已断开，请重新扫码");
            }
            0
        }
        WM_KEYDOWN => {
            if wparam == VK_ESCAPE_KEY {
                DestroyWindow(hwnd);
            }
            0
        }
        WM_QUERYENDSESSION => 1,
        WM_CLOSE => {
            DestroyWindow(hwnd);
            0
        }
        WM_DESTROY => {
            let mut guard = QR_HWND.lock().unwrap();
            if *guard == hwnd as isize {
                *guard = 0;
            }
            let mut fg = QR_BTN_FONT.lock().unwrap();
            if *fg != 0 {
                DeleteObject(*fg as HGDIOBJ);
                *fg = 0;
            }
            0
        }
        _ => DefWindowProcW(hwnd, msg, wparam, lparam),
    }
}
