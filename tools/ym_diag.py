#!/usr/bin/env python3
"""Diagnóstico de YouTube Music para Harmony.

Cuando la reproducción falla, comprueba por capas qué está roto: red,
clientes obsoletos, API, extracción de streams (ruta NewPipe), cuenta o el
vídeo concreto — y sugiere qué adaptar en el app.

Las definiciones de cliente se leen de
innertube/src/main/java/com/zionhuang/innertube/models/YouTubeClient.kt para
probar exactamente lo que usa Harmony (sin duplicar versiones).

Uso:
    python3 tools/ym_diag.py [--video ID] [--cookie CADENA] [--proxy URL]
    python3 tools/ym_diag.py --selftest

Códigos de salida: 0 = la ruta de reproducción parece sana, 1 = algo roto.

Vive en tools/ y no es un módulo de Gradle: queda fuera del empaquetado de
la aplicación. Solo usa la biblioteca estándar.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
CLIENTS_KT = (
    REPO_ROOT
    / "innertube/src/main/java/com/zionhuang/innertube/models/YouTubeClient.kt"
)

ORIGIN = "https://music.youtube.com"
API_URL = ORIGIN + "/youtubei/v1/"
DEFAULT_VIDEO = "jF4KKOsoyDs"  # mismo vídeo de prueba que innertube/src/test
# Cadena de reproducción real del app (YTPlayerUtils): main + fallbacks + metadata.
PLAYBACK_CHAIN = ["ANDROID_VR_NO_AUTH", "VISIONOS", "IOS", "WEB_REMIX"]
GL, HL = "US", "en"  # valores por defecto del app cuando no hay locale
TIMEOUT = 15
# Mismo patrón que VISITOR_DATA_REGEX en innertube YouTube.kt
VISITOR_DATA_RE = re.compile(r"^Cg[t|s]")


class NetworkError(Exception):
    pass


# ---------------------------------------------------------------------------
# YouTubeClient.kt
# ---------------------------------------------------------------------------

def parse_clients_kt(text: str) -> dict:
    """Extrae los clientes del companion object de YouTubeClient.kt."""
    constants = dict(re.findall(r'const val (\w+) = "([^"]*)"', text))
    clients = {}
    entries = re.findall(r"val (\w+) = YouTubeClient\((.*?)\n\s*\)", text, re.S)
    for name, body in entries:
        fields = {}
        for key, raw in re.findall(r"(\w+) = (\"[^\"]*\"|true|false|[\w.]+)", body):
            if raw.startswith('"'):
                fields[key] = raw[1:-1]
            elif raw == "true":
                fields[key] = True
            elif raw == "false":
                fields[key] = False
            else:
                fields[key] = constants.get(raw)
        if not fields.get("clientName") or not fields.get("clientVersion"):
            continue
        clients[name] = {
            "clientName": fields["clientName"],
            "clientVersion": fields["clientVersion"],
            "clientId": fields.get("clientId", ""),
            "userAgent": fields.get("userAgent", ""),
            "osVersion": fields.get("osVersion"),
            "useSignatureTimestamp": fields.get("useSignatureTimestamp", False),
            "useWebPoTokens": fields.get("useWebPoTokens", False),
            "loginSupported": fields.get("loginSupported", False),
            "loginRequired": fields.get("loginRequired", False),
        }
    return clients


# ---------------------------------------------------------------------------
# HTTP (mismas cabeceras que InnerTube.kt)
# ---------------------------------------------------------------------------

def make_opener(proxy: str | None):
    if not proxy:
        return urllib.request.build_opener()
    return urllib.request.build_opener(
        urllib.request.ProxyHandler({"http": proxy, "https": proxy})
    )


def request(opener, url: str, headers: dict | None = None, data: bytes | None = None):
    req = urllib.request.Request(url, data=data, headers=headers or {})
    try:
        with opener.open(req, timeout=TIMEOUT) as resp:
            return resp.getcode(), resp.read()
    except urllib.error.HTTPError as e:
        return e.code, e.read()
    except (urllib.error.URLError, OSError) as e:
        raise NetworkError(f"{urllib.parse.urlsplit(url).netloc}: {e}") from e


def parse_cookie(value: str) -> dict:
    out = {}
    for part in value.split(";"):
        if "=" in part:
            key, val = part.split("=", 1)
            out[key.strip()] = val.strip()
    return out


def auth_headers(cookie_map: dict) -> dict:
    """SAPISIDHASH igual que InnerTube.ytClient."""
    if "SAPISID" not in cookie_map:
        return {}
    ts = int(time.time())
    digest = hashlib.sha1(f"{ts} {cookie_map['SAPISID']} {ORIGIN}".encode()).hexdigest()
    return {
        "Authorization": (
            f"SAPISIDHASH {ts}_{digest} SAPISID1PHASH {ts}_{digest} SAPISID3PHASH {ts}_{digest}"
        )
    }


def client_headers(client: dict, cookie: str | None, cookie_map: dict) -> dict:
    headers = {
        "X-Goog-Api-Format-Version": "1",
        # El header Client-Name lleva el clientId (no es un typo: InnerTube.kt).
        "X-YouTube-Client-Name": client["clientId"],
        "X-YouTube-Client-Version": client["clientVersion"],
        "X-Origin": ORIGIN,
        "Referer": ORIGIN + "/",
        "User-Agent": client["userAgent"],
        "Content-Type": "application/json",
    }
    if cookie:
        headers["cookie"] = cookie
        headers.update(auth_headers(cookie_map))
    return headers


# ---------------------------------------------------------------------------
# Comprobaciones
# ---------------------------------------------------------------------------

def _walk_all(node):
    yield node
    if isinstance(node, dict):
        for value in node.values():
            yield from _walk_all(value)
    elif isinstance(node, list):
        for value in node:
            yield from _walk_all(value)


def find_visitor(data):
    for node in _walk_all(data):
        if isinstance(node, str) and VISITOR_DATA_RE.match(node):
            return node
    return None


def find_client_versions(data) -> dict:
    versions = {}
    for node in _walk_all(data):
        if isinstance(node, dict) and "clientName" in node and "clientVersion" in node:
            versions[node["clientName"]] = node["clientVersion"]
    return versions


def fetch_swjs(opener, ua: str):
    """visitorData y versiones de cliente actuales, como YouTube.visitorData()."""
    status, raw = request(opener, ORIGIN + "/sw.js_data", {"User-Agent": ua})
    if status != 200:
        return None, {}
    data = json.loads(raw[5:].decode("utf-8", "replace"))
    return find_visitor(data), find_client_versions(data)


def extract_signature_timestamp(html: bytes):
    match = re.search(rb'"signatureTimestamp":(\d+)', html)
    return int(match.group(1)) if match else None


def fetch_signature_timestamp(opener, video_id: str, ua: str, cookie, cookie_map):
    headers = {"User-Agent": ua}
    if cookie:
        headers["cookie"] = cookie
        headers.update(auth_headers(cookie_map))
    status, raw = request(opener, f"https://www.youtube.com/watch?v={video_id}", headers)
    return extract_signature_timestamp(raw) if status == 200 else None


def player_call(opener, client, video_id, visitor_data, sig_ts, cookie, cookie_map):
    """POST player con el mismo cuerpo que InnerTube.player + PlayerBody."""
    ctx_client = {
        "clientName": client["clientName"],
        "clientVersion": client["clientVersion"],
        "gl": GL,
        "hl": HL,
    }
    if client["osVersion"]:
        ctx_client["osVersion"] = client["osVersion"]
    if visitor_data:
        ctx_client["visitorData"] = visitor_data
    body = {
        "context": {
            "client": ctx_client,
            "request": {"internalExperimentFlags": [], "useSsl": True},
            "user": {"lockedSafetyMode": False},
        },
        "videoId": video_id,
        "contentCheckOk": True,
        "racyCheckOk": True,
    }
    if client["useSignatureTimestamp"] and sig_ts is not None:
        body["playbackContext"] = {"contentPlaybackContext": {"signatureTimestamp": sig_ts}}
    # serviceIntegrityDimensions (pot) se omite: el token PO es nativo del app.
    data = json.dumps(body).encode()
    return request(opener, API_URL + "player?prettyPrint=false",
                   client_headers(client, cookie, cookie_map), data)


def classify_playability(resp: dict):
    status = (resp.get("playabilityStatus") or {}).get("status", "?")
    reason = (resp.get("playabilityStatus") or {}).get("reason")
    if status == "OK":
        return "OK", reason
    text = (reason or "").lower()
    if "age" in text:
        return "AGE", reason
    if status == "LOGIN_REQUIRED" or "sign in" in text:
        return "LOGIN", reason
    if ("not available" in text or "unavailable" in text or "region" in text
            or "other websites" in text or "private" in text):
        return "REGION", reason
    return "ERROR", reason


def pick_audio_format(resp: dict):
    formats = [
        f for f in (resp.get("streamingData") or {}).get("adaptiveFormats", [])
        if (f.get("mimeType") or "").startswith("audio/")
    ]
    # Approxima findFormat de YTPlayerUtils: prefiere opus/webm y bitrate alto.
    formats.sort(
        key=lambda f: (f.get("mimeType", "").startswith("audio/webm"), f.get("bitrate", 0)),
        reverse=True,
    )
    return formats[0] if formats else None


def verify_stream(opener, url: str):
    """Igual que validateStatus de YTPlayerUtils: Range bytes=0-0."""
    try:
        status, _ = request(opener, url, {"Range": "bytes=0-0"})
        return 200 <= status < 300, status
    except NetworkError as e:
        return False, str(e)


# ---------------------------------------------------------------------------
# Diagnóstico
# ---------------------------------------------------------------------------

def diagnose(args) -> int:
    try:
        clients = parse_clients_kt(CLIENTS_KT.read_text(encoding="utf-8"))
    except OSError as e:
        print(f"❌ No se pudo leer {CLIENTS_KT}: {e}")
        return 1
    if not clients:
        print(f"❌ No se encontraron clientes en {CLIENTS_KT}")
        return 1

    names = [n.strip() for n in args.clients.split(",")] if args.clients else PLAYBACK_CHAIN
    missing = [n for n in names if n not in clients]
    selected = [(n, clients[n]) for n in names if n in clients]
    if missing:
        print(f"⚠️ No están en YouTubeClient.kt: {', '.join(missing)}")
    if not selected:
        print("❌ Ningún cliente seleccionado existe")
        return 1

    ua_web = clients.get("WEB", selected[0][1])["userAgent"]
    cookie = args.cookie
    cookie_map = parse_cookie(cookie) if cookie else {}
    opener = make_opener(args.proxy)

    print(f"== Harmony · diagnóstico YouTube Music ==")
    print(f"vídeo: {args.video} | cookie: {'sí' if cookie else 'no'} | "
          f"proxy: {args.proxy or 'ninguno'} | locale: {GL}/{HL}")

    verdict = []
    drift = []

    # 1. Red
    try:
        status, _ = request(opener, ORIGIN, {"User-Agent": ua_web})
    except NetworkError as e:
        print(f"\n[1] Red ❌ {e}")
        print("\nVEREDICTO: problema de red/proxy/región hacia music.youtube.com; "
              "no es la API ni el código del app.")
        return 1
    print(f"[1] Red ✅ music.youtube.com → HTTP {status}")
    if status >= 400:
        print(f"    ⚠️ HTTP {status} en la portada; seguimos para ver si la API responde")

    # 2. sw.js_data: visitorData + versiones actuales
    visitor_data, versions = None, {}
    swjs_ok = False
    try:
        visitor_data, versions = fetch_swjs(opener, ua_web)
        swjs_ok = True
    except (NetworkError, json.JSONDecodeError) as e:
        print(f"[2] sw.js_data ❌ {e} (YouTube cambió el formato; seguimos sin visitorData)")
    if visitor_data:
        print(f"[2] sw.js_data ✅ visitorData {visitor_data[:16]}…")
    else:
        print("[2] sw.js_data ⚠️ sin visitorData extraíble")
    for name in ("WEB", "WEB_REMIX"):
        current, hardcoded = versions.get(name), clients.get(name, {}).get("clientVersion")
        if current and hardcoded:
            if current == hardcoded:
                print(f"    ✅ {name}: {current} (igual que el app)")
            else:
                print(f"    ⚠️ {name}: YouTube sirve {current}, el app usa {hardcoded}")
                drift.append(f"{name}: subir clientVersion a {current} en YouTubeClient.kt")
    if swjs_ok and not versions:
        print("    ⚠️ versiones actuales no extraíbles de sw.js_data (¿formato cambió?)")

    # 3. signatureTimestamp (ruta NewPipe)
    sig_ts, sig_ts_error = None, None
    try:
        sig_ts = fetch_signature_timestamp(opener, args.video, ua_web, cookie, cookie_map)
    except NetworkError as e:
        sig_ts_error = str(e)
    if sig_ts_error:
        print(f"[3] watch page ❌ {sig_ts_error}")
    elif sig_ts is None:
        print("[3] signatureTimestamp ❌ no encontrado en la watch page")
        print("    → NewPipeUtils.getSignatureTimestamp probablemente roto; "
              "afecta a clientes con useSignatureTimestamp")
        verdict.append("signatureTimestamp no encontrado en la watch page → "
                       "NewPipeUtils.getSignatureTimestamp fallará (misma fuente); "
                       "afecta a clientes con useSignatureTimestamp")
    else:
        print(f"[3] signatureTimestamp ✅ {sig_ts}")

    # 4. player por cliente
    print(f"[4] player por cliente ({args.video}):")
    results = []
    for name, client in selected:
        result = {"name": name, "http": None, "klass": None, "reason": None,
                  "stream": None, "cipher_only": False}
        try:
            status, raw = player_call(opener, client, args.video, visitor_data,
                                      sig_ts, cookie, cookie_map)
        except NetworkError as e:
            print(f"    {name}: ❌ {e}")
            results.append(result)
            continue
        result["http"] = status
        if status != 200:
            hint = ("rate limit" if status == 429
                    else "cliente rechazado (versión obsoleta o bloqueo)")
            print(f"    {name}: ❌ HTTP {status} → {hint}")
            results.append(result)
            continue
        try:
            resp = json.loads(raw)
        except json.JSONDecodeError:
            print(f"    {name}: ❌ respuesta no es JSON: {raw[:120]!r}")
            results.append(result)
            continue
        klass, reason = classify_playability(resp)
        result["klass"], result["reason"] = klass, reason
        extra = f" ({reason})" if reason else ""
        if klass != "OK":
            print(f"    {name}: ❌ {klass}{extra}")
            results.append(result)
            continue
        fmt = pick_audio_format(resp)
        if fmt is None:
            print(f"    {name}: ⚠️ OK pero sin formatos de audio (¿SABR?)")
            results.append(result)
            continue
        url = fmt.get("url")
        if url:
            ok, stream = verify_stream(opener, url)
            result["stream"] = ok
            print(f"    {name}: ✅ OK · audio {fmt.get('mimeType')} · "
                  f"stream {'✅' if ok else '❌'} HTTP {stream}")
        elif fmt.get("signatureCipher"):
            result["cipher_only"] = True
            print(f"    {name}: ✅ OK · solo signatureCipher "
                  "(requiere el desencriptado NewPipe del app)")
        else:
            print(f"    {name}: ⚠️ OK · formato sin url ni cipher")
        results.append(result)

    # 5. Veredicto
    print("\n[5] VEREDICTO:")
    main = results[0] if selected[0][0] == PLAYBACK_CHAIN[0] else None
    others_ok = [r for r in results[1:] if r["klass"] == "OK"]
    if main and main["http"] is not None and main["http"] != 200:
        if others_ok:
            verdict.append(
                f"MAIN_CLIENT {main['name']} falla (HTTP {main['http']}) pero otros clientes "
                "funcionan → el app aborta en mainPlayerResponse.getOrThrow() antes de los "
                "fallbacks; sube su clientVersion en YouTubeClient.kt")
        else:
            verdict.append(f"MAIN_CLIENT {main['name']} falla (HTTP {main['http']})")
    if all(r["http"] is None or r["http"] != 200 for r in results):
        verdict.append("todos los clientes rechazados por la API → versión obsoleta o "
                       "bloqueo general; actualiza YouTubeClient.kt")
    for r in results:
        if r["klass"] == "AGE":
            verdict.append(f"{r['name']}: restricción de edad → específico del vídeo, "
                           "no bug del app")
        elif r["klass"] == "LOGIN":
            verdict.append(f"{r['name']}: requiere login → prueba con --cookie")
        elif r["klass"] == "REGION":
            verdict.append(f"{r['name']}: vídeo no disponible (región/privado/embed) → "
                           "específico del vídeo")
        if r["cipher_only"]:
            verdict.append(f"{r['name']}: formatos solo con signatureCipher → si el app "
                           "falla con 'Could not find stream url', YouTube cambió la "
                           "ofuscación que desencripta NewPipe")
        if r["stream"] is False:
            verdict.append(f"{r['name']}: la URL devuelve error → gateada "
                           "(pot/expiración/IP); WEB_REMIX necesita el pot nativo del app")
    for line in drift:
        verdict.append(f"versions: {line}")
    if not verdict:
        if any(r["klass"] == "OK" and r["stream"] for r in results):
            verdict.append("API y streams funcionan desde esta máquina → el fallo "
                           "probablemente es local del app (PO token nativo, SABR, "
                           "dispositivo) o del vídeo; prueba con --video <id del tema "
                           "que falla>")
        else:
            verdict.append("ningún cliente completamente sano → revisa los fallos arriba")
    for line in verdict:
        print(f"    • {line}")
    print("\nLimitación: el script no puede emular el token PO nativo ni SABR; "
          "WEB_REMIX sin pot puede fallar aquí aunque en el app funcione.")

    healthy = any(r["klass"] == "OK" and r["stream"] for r in results)
    return 0 if healthy else 1


# ---------------------------------------------------------------------------
# Selftest (sin red)
# ---------------------------------------------------------------------------

def selftest() -> int:
    failures = []
    total = []

    def check(name, cond):
        print(("PASS " if cond else "FAIL ") + name)
        total.append(name)
        if not cond:
            failures.append(name)

    fixture = """
    companion object {
        const val USER_AGENT_WEB = "Mozilla/5.0 (test)";

        val ANDROID_VR = YouTubeClient(
            clientName = "ANDROID_VR",
            clientVersion = "1.61.48",
            clientId = "28",
            userAgent = USER_AGENT_WEB,
            loginSupported = false,
            useSignatureTimestamp = false
        )

        val WEB_REMIX = YouTubeClient(
            clientName = "WEB_REMIX",
            clientVersion = "1.20250310.01.00",
            clientId = "67",
            userAgent = USER_AGENT_WEB,
            loginSupported = true,
            useSignatureTimestamp = true,
            useWebPoTokens = true,
        )
    }
    """
    clients = parse_clients_kt(fixture)
    check("parse: dos clientes", set(clients) == {"ANDROID_VR", "WEB_REMIX"})
    check("parse: constantes resueltas",
          clients["WEB_REMIX"]["userAgent"] == "Mozilla/5.0 (test)")
    check("parse: flags booleanos",
          clients["WEB_REMIX"]["useWebPoTokens"] is True
          and clients["ANDROID_VR"]["useSignatureTimestamp"] is False)
    check("parse: ausentes por defecto", clients["ANDROID_VR"]["osVersion"] is None)

    data = ["a", ["b", [{"clientName": "WEB", "clientVersion": "2.20260101.00.00"},
                        "CgtFakeVisitor"], ["x"]]]
    check("swjs: visitorData", find_visitor(data) == "CgtFakeVisitor")
    check("swjs: versiones",
          find_client_versions(data) == {"WEB": "2.20260101.00.00"})

    check("sigts: regex",
          extract_signature_timestamp(b'x"signatureTimestamp":1234567890,y') == 1234567890)

    check("classify: OK",
          classify_playability({"playabilityStatus": {"status": "OK"}})[0] == "OK")
    check("classify: edad",
          classify_playability({"playabilityStatus": {
              "status": "LOGIN_REQUIRED", "reason": "Please sign in to confirm your age"}})[0] == "AGE")
    check("classify: login",
          classify_playability({"playabilityStatus": {
              "status": "LOGIN_REQUIRED", "reason": "Sign in to watch"}})[0] == "LOGIN")
    check("classify: unavailable",
          classify_playability({"playabilityStatus": {
              "status": "ERROR", "reason": "Video unavailable"}})[0] == "REGION")

    cookie_map = parse_cookie("a=1; SAPISID=abc123; d=4")
    check("cookie: parseo", cookie_map == {"a": "1", "SAPISID": "abc123", "d": "4"})
    auth = auth_headers(cookie_map).get("Authorization", "")
    check("cookie: SAPISIDHASH",
          re.match(r"^SAPISIDHASH \d+_[0-9a-f]{40} SAPISID1PHASH \d+_[0-9a-f]{40} "
                   r"SAPISID3PHASH \d+_[0-9a-f]{40}$", auth) is not None)

    resp = {"streamingData": {"adaptiveFormats": [
        {"mimeType": "audio/mp4", "bitrate": 128000, "url": "u1"},
        {"mimeType": "audio/webm", "bitrate": 48000, "url": "u2"},
        {"mimeType": "video/mp4", "bitrate": 720000, "url": "u3"},
    ]}}
    check("formats: elige webm de audio", pick_audio_format(resp)["url"] == "u2")

    print(f"\nselftest: {len(total) - len(failures)} OK, {len(failures)} fallos")
    return 1 if failures else 0


def main():
    parser = argparse.ArgumentParser(
        description="Diagnostica por qué YouTube Music no reproduce en Harmony.")
    parser.add_argument("--video", default=DEFAULT_VIDEO,
                        help=f"id del vídeo a diagnosticar (por defecto {DEFAULT_VIDEO})")
    parser.add_argument("--cookie", default=None,
                        help="cadena de cookies del navegador (con SAPISID para login)")
    parser.add_argument("--proxy", default=None,
                        help="proxy para probar como en el app, ej. http://127.0.0.1:8080")
    parser.add_argument("--clients", default=None,
                        help="clientes a probar (coma), por defecto la cadena de reproducción")
    parser.add_argument("--selftest", action="store_true",
                        help="ejecuta pruebas sin red y sale")
    args = parser.parse_args()
    if args.selftest:
        return selftest()
    return diagnose(args)


if __name__ == "__main__":
    sys.exit(main())