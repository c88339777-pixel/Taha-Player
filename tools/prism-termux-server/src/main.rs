use prism_engine::{DownloadHandle, DownloadRequest, Engine, ResumeState, Url};
use serde_json::{json, Value};
use std::{collections::HashMap, path::PathBuf, sync::Arc};
use tokio::{io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader}, net::{TcpListener, TcpStream}, sync::Mutex};

#[derive(Clone)]
struct Entry {
    url: String,
    handle: Option<DownloadHandle>,
    resume: Option<ResumeState>,
    status: String,
}
type Jobs = Arc<Mutex<HashMap<String, Entry>>>;

#[tokio::main]
async fn main() -> Result<(), Box<dyn std::error::Error>> {
    let home = std::env::var("HOME")?;
    let dir = PathBuf::from(home).join("storage/shared/Movies/Xylen");
    tokio::fs::create_dir_all(&dir).await?;
    let engine = Engine::default();
    let jobs: Jobs = Arc::new(Mutex::new(HashMap::new()));
    let listener = TcpListener::bind("127.0.0.1:8765").await?;
    println!("Prism bridge listening on http://127.0.0.1:8765");
    println!("Download folder: {}", dir.display());

    loop {
        let (stream, _) = listener.accept().await?;
        let engine = engine.clone();
        let jobs = jobs.clone();
        let dir = dir.clone();
        tokio::spawn(async move {
            if let Err(e) = serve(stream, engine, jobs, dir).await {
                eprintln!("request error: {e}");
            }
        });
    }
}

async fn serve(stream: TcpStream, engine: Engine, jobs: Jobs, dir: PathBuf) -> Result<(), Box<dyn std::error::Error + Send + Sync>> {
    let mut reader = BufReader::new(stream);
    let mut first = String::new();
    reader.read_line(&mut first).await?;
    let mut parts = first.split_whitespace();
    let method = parts.next().unwrap_or("");
    let path = parts.next().unwrap_or("/");
    let mut length = 0usize;
    loop {
        let mut line = String::new();
        reader.read_line(&mut line).await?;
        if line == "\r\n" || line.is_empty() { break; }
        if let Some((k, v)) = line.split_once(':') {
            if k.eq_ignore_ascii_case("content-length") { length = v.trim().parse().unwrap_or(0); }
        }
    }
    let mut body = vec![0u8; length.min(1024 * 1024)];
    if !body.is_empty() { reader.read_exact(&mut body).await?; }
    let input: Value = serde_json::from_slice(&body).unwrap_or(Value::Null);

    let (status, output) = match (method, path) {
        ("GET", "/health") => (200, json!({"ok":true,"engine":"Prism"})),
        ("GET", "/downloads") => {
            let map = jobs.lock().await;
            let mut list = Vec::new();
            for (id, entry) in map.iter() {
                let snap = entry.handle.as_ref().map(|h| h.snapshot());
                let state = snap.as_ref().map(|s| format!("{:?}", s.state).to_lowercase()).unwrap_or_else(|| entry.status.clone());
                list.push(json!({
                    "id": id, "url": entry.url, "state": state,
                    "downloaded": snap.as_ref().map(|s| s.downloaded).unwrap_or_else(|| entry.resume.as_ref().map(|r| r.downloaded()).unwrap_or(0)),
                    "total": snap.as_ref().and_then(|s| s.total),
                    "speed": snap.as_ref().map(|s| s.speed).unwrap_or(0),
                    "file_name": snap.as_ref().and_then(|s| s.file_name.clone()),
                    "path": snap.as_ref().and_then(|s| s.path.as_ref().map(|p| p.to_string_lossy().to_string()))
                        .or_else(|| entry.resume.as_ref().map(|r| r.final_path.to_string_lossy().to_string())),
                    "resumable": snap.as_ref().map(|s| s.resumable).unwrap_or(entry.resume.is_some())
                }));
            }
            (200, json!({"downloads":list}))
        }
        ("POST", "/download") => {
            let raw = input.get("url").and_then(Value::as_str).unwrap_or("");
            match Url::parse(raw) {
                Ok(url) if matches!(url.scheme(), "http" | "https" | "ftp" | "ftps") => {
                    let req = DownloadRequest::new(url, dir);
                    let handle = engine.start(req, None, vec![]);
                    let id = handle.id().to_string();
                    jobs.lock().await.insert(id.clone(), Entry { url: raw.to_string(), handle: Some(handle), resume: None, status: "probing".into() });
                    (200, json!({"ok":true,"id":id}))
                }
                _ => (400, json!({"error":"A valid HTTP, HTTPS, FTP or FTPS URL is required"}))
            }
        }
        _ if method == "POST" && path.starts_with("/pause/") => {
            let id = path.trim_start_matches("/pause/");
            let handle = { jobs.lock().await.get(id).and_then(|e| e.handle.clone()) };
            if let Some(handle) = handle {
                let state = handle.pause().await;
                let mut map = jobs.lock().await;
                if let Some(entry) = map.get_mut(id) {
                    entry.resume = state;
                    entry.handle = None;
                    entry.status = "paused".into();
                }
                (200, json!({"ok":true}))
            } else { (404, json!({"error":"Download not found or not running"})) }
        }
        _ if method == "POST" && path.starts_with("/resume/") => {
            let id = path.trim_start_matches("/resume/");
            let mut map = jobs.lock().await;
            if let Some(entry) = map.get_mut(id) {
                if entry.handle.as_ref().is_some_and(|h| !h.is_finished()) {
                    (409, json!({"error":"Download is already running"}))
                } else {
                    let url = Url::parse(&entry.url)?;
                    let req = DownloadRequest::new(url, dir);
                    let handle = engine.start(req, entry.resume.take(), vec![]);
                    entry.handle = Some(handle);
                    entry.status = "probing".into();
                    (200, json!({"ok":true}))
                }
            } else { (404, json!({"error":"Download not found"})) }
        }
        _ if method == "POST" && path.starts_with("/remove/") => {
            let id = path.trim_start_matches("/remove/");
            let entry = jobs.lock().await.remove(id);
            if let Some(entry) = entry {
                if let Some(handle) = entry.handle {
                    if !handle.is_finished() { handle.cancel(true); }
                }
                (200, json!({"ok":true}))
            } else { (404, json!({"error":"Download not found"})) }
        }
        _ => (404, json!({"error":"Not found"}))
    };

    let bytes = serde_json::to_vec(&output)?;
    let reason = if status == 200 { "OK" } else if status == 400 { "Bad Request" } else if status == 409 { "Conflict" } else { "Not Found" };
    let response = format!("HTTP/1.1 {status} {reason}\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: {}\r\nConnection: close\r\nAccess-Control-Allow-Origin: *\r\n\r\n", bytes.len());
    let stream = reader.get_mut();
    stream.write_all(response.as_bytes()).await?;
    stream.write_all(&bytes).await?;
    stream.shutdown().await?;
    Ok(())
}
