import http.server, os, re, sys

# http.server ignores "Range", which real video hosts support and players rely on to seek
class H(http.server.SimpleHTTPRequestHandler):
  def do_GET(self):
    path = self.translate_path(self.path)
    m = re.match(r'bytes=(\d+)-(\d*)', self.headers.get('Range', ''))
    if not m or not os.path.isfile(path): return super().do_GET()
    size = os.path.getsize(path)
    a = int(m[1]); b = min(int(m[2] or size - 1), size - 1)
    self.send_response(206)
    self.send_header('Content-Type', self.guess_type(path))
    self.send_header('Accept-Ranges', 'bytes')
    self.send_header('Content-Range', 'bytes %d-%d/%d' % (a, b, size))
    self.send_header('Content-Length', str(max(0, b - a + 1)))
    self.end_headers()
    with open(path, 'rb') as f:
      f.seek(a)
      left = b - a + 1
      while left > 0:
        chunk = f.read(min(65536, left))
        if not chunk: break
        try: self.wfile.write(chunk)
        except OSError: return
        left -= len(chunk)

os.chdir(sys.argv[1])
http.server.ThreadingHTTPServer(('', 8000), H).serve_forever()
