#!/usr/bin/env python3
"""Serve a local GitHub-like update endpoint and a test APK."""

import argparse
import json
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlsplit


API_PATH = "/repos/Kraata-code/Harmony/releases/latest"
APK_PATH = "/app-release.apk"


class UpdateHandler(BaseHTTPRequestHandler):
    apk_file: Path
    version: str
    download_url: str

    def do_GET(self) -> None:
        path = urlsplit(self.path).path
        if path == API_PATH:
            self._send_json(
                {
                    "tag_name": f"v{self.version}",
                    "body": (
                        "Lorem ipsum dolor sit amet, consectetur adipiscing elit.\n\n"
                        "Sed do eiusmod tempor incididunt ut labore et dolore magna aliqua. "
                        "Ut enim ad minim veniam, quis nostrud exercitation ullamco laboris "
                        "nisi ut aliquip ex ea commodo consequat.\n\n"
                        "Duis aute irure dolor in reprehenderit in voluptate velit esse cillum "
                        "dolore eu fugiat nulla pariatur."
                    ),
                    "assets": [
                        {
                            "name": f"Harmony-{self.version}-core-debug.apk",
                            "browser_download_url": self.download_url,
                        }
                    ],
                }
            )
            return

        if path == APK_PATH:
            self._send_apk()
            return

        self.send_error(404)

    def _send_json(self, payload: dict) -> None:
        body = json.dumps(payload).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _send_apk(self) -> None:
        if not self.apk_file.is_file():
            self.send_error(404, "APK not found")
            return

        self.send_response(200)
        self.send_header("Content-Type", "application/vnd.android.package-archive")
        self.send_header("Content-Length", str(self.apk_file.stat().st_size))
        self.end_headers()
        with self.apk_file.open("rb") as apk:
            while chunk := apk.read(1024 * 1024):
                self.wfile.write(chunk)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", required=True, type=Path)
    parser.add_argument("--version", default="1.0.2")
    parser.add_argument("--bind", default="0.0.0.0")
    parser.add_argument("--port", default=8080, type=int)
    parser.add_argument("--download-base-url", default="http://10.0.2.2:8080")
    args = parser.parse_args()

    if not args.apk.is_file():
        parser.error(f"APK not found: {args.apk}")

    UpdateHandler.apk_file = args.apk.resolve()
    UpdateHandler.version = args.version
    UpdateHandler.download_url = f"{args.download_base_url.rstrip('/')}{APK_PATH}"

    server = ThreadingHTTPServer((args.bind, args.port), UpdateHandler)
    print(f"Update API: http://{args.bind}:{args.port}{API_PATH}")
    print(f"APK: {UpdateHandler.download_url}")
    print("Press Ctrl+C to stop")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
