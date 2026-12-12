"""Serve the RemoteDroid viewer on Windows without external dependencies."""
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import os
import webbrowser

ROOT = Path(__file__).resolve().parent.parent / 'web'

class Handler(SimpleHTTPRequestHandler):
    def __init__(self, *args, **kwargs):
        super().__init__(*args, directory=str(ROOT), **kwargs)

    def end_headers(self):
        self.send_header('Cache-Control', 'no-store')
        self.send_header('X-Content-Type-Options', 'nosniff')
        self.send_header('Content-Security-Policy', "default-src 'self'; connect-src 'self' ws:; img-src 'self' blob: data:; style-src 'self'; script-src 'self'; base-uri 'none'; object-src 'none'")
        super().end_headers()

if __name__ == '__main__':
    os.chdir(ROOT)
    server = ThreadingHTTPServer(('127.0.0.1', 8766), Handler)
    print('RemoteDroid: http://127.0.0.1:8766')
    webbrowser.open('http://127.0.0.1:8766')
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        server.server_close()
