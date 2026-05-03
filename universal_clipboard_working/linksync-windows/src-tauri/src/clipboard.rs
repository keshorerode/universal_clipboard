use std::sync::{Arc, Mutex};
use std::sync::atomic::{AtomicBool, Ordering};
use std::panic::{catch_unwind, AssertUnwindSafe};
use windows::core::w;
use windows::Win32::Foundation::{HWND, HANDLE, HGLOBAL, LPARAM, WPARAM, LRESULT, ERROR_CLASS_ALREADY_EXISTS, GetLastError, GlobalFree};


use windows::Win32::System::DataExchange::{
    OpenClipboard, CloseClipboard, GetClipboardData, SetClipboardData, EmptyClipboard,
    AddClipboardFormatListener, RemoveClipboardFormatListener,
};
use windows::Win32::System::Memory::{GlobalAlloc, GlobalLock, GlobalUnlock, GlobalSize, GMEM_MOVEABLE, GMEM_ZEROINIT};

use windows::Win32::UI::WindowsAndMessaging::{
    WNDCLASSW, CreateWindowExW, WINDOW_EX_STYLE, WINDOW_STYLE, CW_USEDEFAULT, HMENU,
    GetMessageW, TranslateMessage, DispatchMessageW, MSG, WM_CREATE, SetWindowLongPtrW,
    GWLP_USERDATA, GetWindowLongPtrW, DefWindowProcW, RegisterClassW,
    CREATESTRUCTW, WM_CLIPBOARDUPDATE,
};
use windows::Win32::System::Ole::{CF_UNICODETEXT, CF_DIB, CF_DIBV5};

use windows::Win32::UI::Input::KeyboardAndMouse::*;
use windows::Win32::System::LibraryLoader::GetModuleHandleW;
use tauri::{AppHandle, Manager, Emitter};
use anyhow::{Result, Context};
use crate::db::{DbManager, ClipboardEntry};
use crate::network::{NetState, ClipboardUpdateParams, internal_broadcast_clipboard_update};
use crate::auth::IdentityManager;
use tauri_plugin_notification::NotificationExt;
use sha2::{Sha256, Digest};
use chrono::Utc;
use regex::Regex;
use once_cell::sync::Lazy;


static URL_REGEX: Lazy<Regex> = Lazy::new(|| {
    // Robust regex to detect URLs starting with http://, https://, or www.
    // Handles various formats like long search queries and complex paths
    Regex::new(r"(?i)^(https?://|www\.)\S+$").unwrap()
});

use base64::{prelude::BASE64_STANDARD, Engine};
use std::io::Cursor;
use image::ImageFormat;



pub struct ClipboardManager {
    app_handle: AppHandle,
    last_sent_hash: Arc<Mutex<String>>,
    last_received_hash: Arc<Mutex<String>>,
    is_injecting: Arc<AtomicBool>,
}

impl ClipboardManager {
    pub fn new(app_handle: AppHandle) -> Self {
        Self {
            app_handle,
            last_sent_hash: Arc::new(Mutex::new(String::new())),
            last_received_hash: Arc::new(Mutex::new(String::new())),
            is_injecting: Arc::new(AtomicBool::new(false)),
        }
    }

    pub fn start_listener(self: Arc<Self>) {
        let manager = self.clone();
        std::thread::spawn(move || {
            if let Err(e) = manager.run_message_loop() {
                eprintln!("[CLIPBOARD] Listener failed: {:?}", e);
            }
        });
    }

    fn run_message_loop(&self) -> Result<()> {
        unsafe {
            let instance = GetModuleHandleW(None).context("Failed to get module handle")?;
            let class_name = w!("LinkSyncClipboardListener");

            let wnd_class = WNDCLASSW {
                lpfnWndProc: Some(Self::wnd_proc),
                hInstance: instance.into(),
                lpszClassName: class_name,
                ..Default::default()
            };

            if RegisterClassW(&wnd_class) == 0 {
                let err = GetLastError();
                if err != ERROR_CLASS_ALREADY_EXISTS {
                    anyhow::bail!("Failed to register window class: {:?}", err);
                }
            }

            let hwnd = CreateWindowExW(
                WINDOW_EX_STYLE(0),
                class_name,
                w!("LinkSync Clipboard Listener"),
                WINDOW_STYLE(0),
                CW_USEDEFAULT,
                CW_USEDEFAULT,
                CW_USEDEFAULT,
                CW_USEDEFAULT,
                HWND::default(),
                HMENU::default(),
                instance,
                Some(self as *const _ as *const _),
            ).context("Failed to create clipboard window")?;

            if hwnd.0.is_null() {
                anyhow::bail!("HWND is null after CreateWindowExW");
            }

            match AddClipboardFormatListener(hwnd) {
                Ok(_) => println!("[CLIPBOARD] ✅ Successfully registered Windows Clipboard Listener."),
                Err(e) => eprintln!("[CLIPBOARD] ❌ Failed to add clipboard format listener: {:?}", e),
            }

            let mut msg = MSG::default();
            while GetMessageW(&mut msg, HWND::default(), 0, 0).as_bool() {
                TranslateMessage(&msg);
                DispatchMessageW(&msg);
            }

            RemoveClipboardFormatListener(hwnd).ok();
        }
        Ok(())
    }

    /// ⚡ FIX: Wrapped in catch_unwind to prevent Rust panics from aborting across FFI.
    /// A panic inside an `extern "system"` fn is undefined behavior and causes
    /// STATUS_STACK_BUFFER_OVERRUN crashes.
    extern "system" fn wnd_proc(hwnd: HWND, msg: u32, wparam: WPARAM, lparam: LPARAM) -> LRESULT {
        let result = catch_unwind(AssertUnwindSafe(|| {
            unsafe {
                if msg == WM_CREATE {
                    let create_struct = lparam.0 as *const CREATESTRUCTW;
                    if !create_struct.is_null() {
                        SetWindowLongPtrW(hwnd, GWLP_USERDATA, (*create_struct).lpCreateParams as _);
                    }
                }

                let manager_ptr = GetWindowLongPtrW(hwnd, GWLP_USERDATA) as *const Self;
                if msg == WM_CLIPBOARDUPDATE {
                    println!("[CLIPBOARD] 👂 I heard that copy! (WM_CLIPBOARDUPDATE received)");
                    if !manager_ptr.is_null() {
                        let manager = &*manager_ptr;
                        manager.handle_clipboard_change(false);
                    }
                }

                DefWindowProcW(hwnd, msg, wparam, lparam)
            }
        }));

        match result {
            Ok(lresult) => lresult,
            Err(panic_info) => {
                // ⚡ FIX: Catch the panic instead of letting it abort the process.
                // Log it and return a safe default so the message loop survives.
                eprintln!("[CLIPBOARD] ❌ PANIC caught in wnd_proc (prevented crash): {:?}", panic_info);
                LRESULT(0)
            }
        }
    }

    pub fn check_clipboard_manual(&self) {
        println!("[CLIPBOARD] 🖱️ Forced manual sync requested.");
        self.handle_clipboard_change(true);
    }

    fn handle_clipboard_change(&self, force: bool) {
        if self.is_injecting.load(Ordering::SeqCst) {
            println!("[CLIPBOARD] Ignoring change (injection in progress)");
            return;
        }

        // 1. Try reading as text (including Links)
        let text_result = self.read_clipboard_text();
        
        // 2. Try reading as image
        let image_result = self.read_clipboard_image();

        match (image_result, text_result) {
            (Ok(Some(img_bytes)), _) => {
                let mut hasher = Sha256::new();
                hasher.update(&img_bytes);
                let hash = hex::encode(hasher.finalize());
                
                let mut last_sent = self.last_sent_hash.lock().unwrap();
                let last_received = self.last_received_hash.lock().unwrap();
 
                if !force && (hash == *last_sent || hash == *last_received) {
                    return;
                }
 
                *last_sent = hash.clone();
                let b64_content = BASE64_STANDARD.encode(&img_bytes);
                
                println!("[CLIPBOARD] New Image detected ({} bytes). Syncing...", img_bytes.len());
 
                self.push_clipboard_update(b64_content, "image/png".to_string(), hash);
            }
            (_, Ok(Some(text))) => {
                let mut hasher = Sha256::new();
                hasher.update(text.as_bytes());
                let hash = hex::encode(hasher.finalize());
                
                let mut last_sent = self.last_sent_hash.lock().unwrap();
                let last_received = self.last_received_hash.lock().unwrap();
 
                if !force && (hash == *last_sent || hash == *last_received) {
                    return;
                }
 
                *last_sent = hash.clone();
                let is_url = URL_REGEX.is_match(text.trim());
                let mime_type = if is_url { "text/uri-list".to_string() } else { "text/plain".to_string() };
 
                println!("[CLIPBOARD] New Text/Link detected: {}... (MIME: {})", &text[..text.len().min(10)], mime_type);
 
                self.push_clipboard_update(text, mime_type, hash);
            }
            _ => {
                // No supported content or error already logged
            }
        }
    }

    fn push_clipboard_update(&self, content: String, mime_type: String, hash: String) {
        let db = self.app_handle.state::<DbManager>();
        let entry = ClipboardEntry {
            id: None,
            content: content.clone(),
            mime_type: mime_type.clone(),
            hash: hash.clone(),
            source_device: "self".to_string(),
            timestamp: Utc::now(),
        };

        let app = self.app_handle.clone();
        tauri::async_runtime::spawn(async move {
            let db = app.state::<DbManager>();
            if let Err(e) = db.add_clipboard_entry(entry.clone()).await {
                eprintln!("[DB] Failed to save clipboard history: {:?}", e);
            }
            app.emit("clipboard://update", entry.clone()).ok();

            // 🔄 Task 4.2: Broadcast to network
            let net_state = app.state::<NetState>();
            let identity = app.state::<IdentityManager>();
            
            let content_for_notification = entry.content.clone();
            let params = ClipboardUpdateParams {
                content: entry.content,
                mime: entry.mime_type,
                hash: entry.hash,
                timestamp: entry.timestamp.timestamp_millis(),
                origin_device: identity.get_device_name().to_string(),
            };

            if let Err(e) = internal_broadcast_clipboard_update(&net_state, params, None).await {
                eprintln!("[NETWORK] Failed to broadcast local clipboard update: {}", e);
                println!("[NETWORK] ✅ Broadcast trigger sent.");
            }
        });
    }

    fn read_clipboard_text(&self) -> Result<Option<String>> {
        unsafe {
            if OpenClipboard(HWND::default()).is_err() {
                return Ok(None);
            }

            let handle = match GetClipboardData(CF_UNICODETEXT.0 as u32) {
                Ok(h) => h,
                Err(_) => {
                    let _ = CloseClipboard();
                    return Ok(None);
                }
            };
            
            if handle.is_invalid() {
                let _ = CloseClipboard();
                return Ok(None);
            }

            let hglobal = HGLOBAL(handle.0 as _);
            let ptr = GlobalLock(hglobal);
            if ptr.is_null() {
                let _ = CloseClipboard();
                return Ok(None);
            }

            let byte_size = GlobalSize(hglobal) as usize;
            // ⚡ FIX: Guard against zero-size or too-small allocations
            if byte_size < 2 {
                GlobalUnlock(hglobal).ok();
                CloseClipboard().ok();
                return Ok(None);
            }

            let wide_str = std::slice::from_raw_parts(ptr as *const u16, byte_size / 2);
            let end = wide_str.iter().position(|&c| c == 0).unwrap_or(wide_str.len());
            let text = String::from_utf16_lossy(&wide_str[..end]);

            GlobalUnlock(hglobal).ok();
            CloseClipboard().ok();

            Ok(Some(text))
        }
    }

    fn read_clipboard_image(&self) -> Result<Option<Vec<u8>>> {
        unsafe {
            if OpenClipboard(HWND::default()).is_err() {
                return Ok(None);
            }

            // ⚡ FIX: Modern Windows apps (Snipping Tool) often use CF_DIBV5 (Format 17)
            // We try V5 first for best quality/compatibility, then fall back to standard DIB.
            let handle = match GetClipboardData(CF_DIBV5.0 as u32) {
                Ok(h) => h,
                Err(_) => match GetClipboardData(CF_DIB.0 as u32) {
                    Ok(h) => h,
                    Err(_) => {
                        let _ = CloseClipboard();
                        return Ok(None);
                    }
                }
            };

            if handle.is_invalid() {
                let _ = CloseClipboard();
                return Ok(None);
            }

            let hglobal = HGLOBAL(handle.0 as _);
            let size = GlobalSize(hglobal) as usize;
            let ptr = GlobalLock(hglobal);
            if ptr.is_null() {
                let _ = CloseClipboard();
                return Ok(None);
            }

            // ⚡ FIX: Validate minimum size before accessing raw memory.
            // A BITMAPINFOHEADER is at least 40 bytes. If the data is smaller
            // than 4 bytes, we can't even read the header size field — this was
            // the panic source (dib_content[0..4].try_into().unwrap()) that caused
            // STATUS_STACK_BUFFER_OVERRUN crashes.
            if size < 40 {
                eprintln!("[CLIPBOARD] ⚠️ DIB data too small ({} bytes), skipping image read.", size);
                GlobalUnlock(hglobal).ok();
                CloseClipboard().ok();
                return Ok(None);
            }

            let dib_content = std::slice::from_raw_parts(ptr as *const u8, size);
            
            // Read the BITMAPINFOHEADER size safely
            let info_header_size = u32::from_le_bytes(
                match dib_content[0..4].try_into() {
                    Ok(bytes) => bytes,
                    Err(_) => {
                        eprintln!("[CLIPBOARD] ⚠️ Failed to read DIB header size.");
                        GlobalUnlock(hglobal).ok();
                        CloseClipboard().ok();
                        return Ok(None);
                    }
                }
            );

            // ⚡ FIX: Sanity check — header size should be reasonable (40, 108, or 124 bytes)
            if info_header_size < 40 || info_header_size as usize > size {
                eprintln!("[CLIPBOARD] ⚠️ Invalid DIB header size: {} (data size: {})", info_header_size, size);
                GlobalUnlock(hglobal).ok();
                CloseClipboard().ok();
                return Ok(None);
            }

            // To use the 'image' crate, we need to wrap the DIB in a BMP file header.
            // BITMAPFILEHEADER is 14 bytes.
            let mut bmp_file = Vec::with_capacity(14 + size);
            bmp_file.extend_from_slice(b"BM"); // bfType
            let total_size = (14 + size) as u32;
            bmp_file.extend_from_slice(&total_size.to_le_bytes()); // bfSize
            bmp_file.extend_from_slice(&[0, 0, 0, 0]); // bfReserved1 & 2
            
            let off_bits = 14 + info_header_size; 
            bmp_file.extend_from_slice(&off_bits.to_le_bytes()); // bfOffBits
            bmp_file.extend_from_slice(dib_content);

            GlobalUnlock(hglobal).ok();
            CloseClipboard().ok();

            // Load original BMP data and re-encode as PNG for cross-platform compatibility
            match image::load_from_memory_with_format(&bmp_file, ImageFormat::Bmp) {
                Ok(img) => {
                    let mut png_bytes = Vec::new();
                    img.write_to(&mut Cursor::new(&mut png_bytes), ImageFormat::Png)
                        .map_err(|e| anyhow::anyhow!("Failed to encode as PNG: {:?}", e))?;
                    Ok(Some(png_bytes))
                }
                Err(e) => {
                    eprintln!("[CLIPBOARD] ⚠️ Failed to decode clipboard DIB as BMP: {:?}", e);
                    Ok(None) // ⚡ FIX: Return None instead of propagating error (prevents panic chain)
                }
            }
        }
    }

    pub fn inject_clipboard(&self, content: String, hash: String, mime: &str) -> Result<()> {
        self.is_injecting.store(true, Ordering::SeqCst);
        
        struct InjectionGuard(Arc<AtomicBool>);
        impl Drop for InjectionGuard {
            fn drop(&mut self) {
                self.0.store(false, Ordering::SeqCst);
            }
        }
        let _guard = InjectionGuard(self.is_injecting.clone());
        
        {
            let mut last_received = self.last_received_hash.lock().unwrap();
            *last_received = hash;
        }

        if mime == "image/png" || mime == "image/jpeg" || Self::looks_like_base64_image(&content) {
            // image/jpeg: BT sends use JPEG to keep payload under 1 MB for slow RFCOMM links.
            // looks_like_base64_image: catches Samsung/Pixel devices that send raw base64 bytes
            // as mime=text/plain instead of a proper image mime type.
            if mime != "image/png" && mime != "image/jpeg" {
                eprintln!("[CLIPBOARD] ⚠️ Received image as text/plain — auto-promoting to image injection");
            }
            let bytes = BASE64_STANDARD.decode(&content)
                .map_err(|e| anyhow::anyhow!("Failed to decode Base64 image: {:?}", e))?;
            if let Err(e) = self.save_image_to_pictures(&bytes) {
                eprintln!("[CLIPBOARD] ⚠️ Could not save screenshot to Pictures: {:?}", e);
            }
            self.write_clipboard_image(&bytes)
        } else {
            self.write_clipboard_text(&content)
        }
    }

    fn save_image_to_pictures(&self, img_bytes: &[u8]) -> Result<()> {
        let img = image::load_from_memory(img_bytes)
            .map_err(|e| anyhow::anyhow!("Failed to decode image: {:?}", e))?;

        let pictures_dir = dirs::picture_dir()
            .unwrap_or_else(|| {
                std::env::var("USERPROFILE")
                    .map(|p| std::path::PathBuf::from(p).join("Pictures"))
                    .unwrap_or_else(|_| std::path::PathBuf::from("."))
            });
        let linksync_dir = pictures_dir.join("LinkSync");
        std::fs::create_dir_all(&linksync_dir)?;

        let timestamp = Utc::now().format("%Y%m%d_%H%M%S%.3f").to_string();
        let path = linksync_dir.join(format!("screenshot_{}.png", timestamp));

        img.save_with_format(&path, ImageFormat::Png)
            .map_err(|e| anyhow::anyhow!("Failed to save PNG: {:?}", e))?;

        println!("[CLIPBOARD] 📸 Screenshot saved → {:?}", path);
        Ok(())
    }

    fn looks_like_base64_image(s: &str) -> bool {
        s.starts_with("iVBORw0KGgo") || // PNG
        s.starts_with("UklGR") ||        // WebP (RIFF container)
        s.starts_with("/9j/")            // JPEG
    }

    fn write_clipboard_text(&self, text: &str) -> Result<()> {
        unsafe {
            if OpenClipboard(HWND::default()).is_err() {

                anyhow::bail!("Failed to open clipboard");
            }

            if let Err(e) = EmptyClipboard() {
                let _ = CloseClipboard();
                return Err(anyhow::anyhow!("Failed to empty clipboard: {:?}", e));
            }

            let wide: Vec<u16> = text.encode_utf16().chain(std::iter::once(0)).collect();
            let size = wide.len() * 2;
            
            let handle = GlobalAlloc(GMEM_MOVEABLE, size).context("Failed to allocate global memory")?;
            let ptr = GlobalLock(handle);
            if ptr.is_null() {
                CloseClipboard().ok();
                anyhow::bail!("Failed to lock global memory");
            }

            std::ptr::copy_nonoverlapping(wide.as_ptr(), ptr as *mut u16, wide.len());
            GlobalUnlock(handle).ok();

            if SetClipboardData(CF_UNICODETEXT.0 as u32, HANDLE(handle.0 as _)).is_err() {



                GlobalFree(handle).ok();
                CloseClipboard().ok();
                anyhow::bail!("Failed to set clipboard data");
            }

            CloseClipboard().ok();
            Ok(())
        }
    }

    fn write_clipboard_image(&self, png_bytes: &[u8]) -> Result<()> {
        // 1. Decode image (PNG, WebP, JPEG, etc.) and convert to BMP for the clipboard
        let img = image::load_from_memory(png_bytes)
            .map_err(|e| anyhow::anyhow!("Failed to decode image: {:?}", e))?;
            
        let mut bmp_bytes = Vec::new();
        img.write_to(&mut Cursor::new(&mut bmp_bytes), ImageFormat::Bmp)
            .map_err(|e| anyhow::anyhow!("Failed to convert to BMP: {:?}", e))?;
            
        // 2. Windows SetClipboardData(CF_DIB) expects BITMAPINFO + pixels (NO 14-byte BITMAPFILEHEADER)
        if bmp_bytes.len() < 14 {
            anyhow::bail!("Invalid BMP generated");
        }
        let dib_data = &bmp_bytes[14..];
        
        unsafe {
            if OpenClipboard(HWND::default()).is_err() {
                anyhow::bail!("Failed to open clipboard");
            }

            if let Err(e) = EmptyClipboard() {
                let _ = CloseClipboard();
                return Err(anyhow::anyhow!("Failed to empty clipboard: {:?}", e));
            }

            let handle = GlobalAlloc(GMEM_MOVEABLE, dib_data.len()).context("Failed to allocate global memory")?;
            let ptr = GlobalLock(handle);
            if ptr.is_null() {
                CloseClipboard().ok();
                anyhow::bail!("Failed to lock global memory");
            }

            std::ptr::copy_nonoverlapping(dib_data.as_ptr(), ptr as *mut u8, dib_data.len());
            GlobalUnlock(handle).ok();

            if SetClipboardData(CF_DIB.0 as u32, HANDLE(handle.0 as _)).is_err() {
                GlobalFree(handle).ok();
                CloseClipboard().ok();
                anyhow::bail!("Failed to set clipboard data (CF_DIB)");
            }

            CloseClipboard().ok();
            Ok(())
        }
    }
}
