#!/usr/bin/env python3 -I
"""Builds the Microsoft Store listing folder `listing/` (CSV for Partner Center "Import listing" + the PNG files beside it, no sub-folders).

usage: python3 -I packaging/msstore/build-listing.py      (needs google-chrome for rendering; no other tools)
Inputs: listingData.template.csv (the dump from Partner Center), docs/assets/lighthouse-icon.svg, modules/app-desktop/docs/*.png.
"""
import csv, base64, io, os, subprocess, sys, tempfile, shutil

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(os.path.dirname(HERE))
OUT = os.path.join(HERE, "listing")
ASSETS = OUT                      # flat: the images sit next to the CSV, no folders (Partner Center resolves bare file names)
SHOTS_SRC = os.path.join(ROOT, "modules/app-desktop/docs")
ICON_SVG = open(os.path.join(ROOT, "docs/assets/lighthouse-icon.svg")).read()
FONT = "Ubuntu, 'DejaVu Sans', sans-serif"

# ---------------------------------------------------------------- listing text (en-us)
TEXT = {
 "Title": "lighthouse-ce",           # must stay the name reserved in Partner Center
 "ShortTitle": "Lighthouse",
 "SortTitle": "Lighthouse",
 "VoiceTitle": "Lighthouse",
 "DevStudio": "K3D0",
 "CopyrightTrademarkInformation": "\u00a9 2026 K3D0",
 "ShortDescription": "API testing tool with a SQL query sandbox: HTTP, GraphQL, gRPC, WebSocket, MQTT, MCP and SQL in one place. Collections are plain folders you keep in Git. No account, no telemetry.",
 "Description": """Lighthouse is an API testing tool that also tests SQL queries. Call your API, then check the database behind it, in the same collection, with the same environments, scripts and assertions.

API TESTING
\u2022 HTTP, GraphQL, gRPC, WebSocket, Socket.IO, SSE, SOAP, MQTT, MCP, AI/LLM and raw TCP/UDP requests
\u2022 Scripts and assertions on every response, headless collection runs, data-driven runs from CSV or JSON
\u2022 Mock servers, OAuth 2.0 / OpenID Connect login with ID token validation, TLS and proxy settings
\u2022 Import from Postman, Insomnia or Bruno; export, and generate client code in many languages

SQL QUERY TESTING AND SANDBOX
This is what sets Lighthouse apart from API-only clients.
\u2022 PostgreSQL, SQLite, H2 and SQL Server drivers are included; MySQL, MariaDB, Oracle, Db2 and others can be downloaded on request or added as a JAR
\u2022 Try queries safely: rollback mode for a dry run, read-only mode, row limits and timeouts
\u2022 No database server needed to experiment: use a SQLite or H2 file
\u2022 Bound parameters, assertions on the results, and the same query against local, test or staging by switching the environment
\u2022 Results in a table you can filter, copy and export; generate code for a query in Python, Java, Go, C#, Node.js and more

YOURS, ON YOUR COMPUTER
\u2022 Collections are plain folders of files that you can keep under version control with Git
\u2022 No account and no telemetry: nothing is sent to the publisher
\u2022 The lh command line is installed too: run collections from a terminal or a CI pipeline with lh run

Lighthouse is preview software: check results before relying on it for production work.""",
 "ReleaseNotes": """First release in the Microsoft Store.

\u2022 API testing for HTTP, GraphQL, gRPC, WebSocket, MQTT, MCP and more
\u2022 SQL query testing and sandbox (rollback dry runs, read-only mode, SQLite and H2 included)
\u2022 OAuth 2.0 / OpenID Connect with ID token validation
\u2022 The lh command line, available in any terminal after installing""",
 "Feature1": "API testing for HTTP, GraphQL, gRPC, WebSocket, Socket.IO, SSE, SOAP, MQTT, MCP and AI requests",
 "Feature2": "SQL query testing and sandbox: dry runs by rollback, read-only mode, row limits and timeouts",
 "Feature3": "SQLite, H2, PostgreSQL and SQL Server drivers included; MySQL, MariaDB, Oracle, Db2 on request",
 "Feature4": "Scripts and assertions, data-driven runs and headless collection runs with the lh command line",
 "Feature5": "Mock servers, OAuth 2.0 / OpenID Connect login, TLS and proxy settings",
 "Feature6": "Collections are plain folders under Git: review and share them like code",
 "Feature7": "Environments and variables with a clear precedence view and secret values",
 "Feature8": "Import from Postman, Insomnia and Bruno; generate client code in many languages",
 "Feature9": "No account and no telemetry",
 "MinimumHardwareReq1": "Windows 10 version 1809 or later, or Windows 11",
 "MinimumHardwareReq2": "x64 or ARM64 processor",
 "RecommendedHardwareReq1": "4 GB of memory or more",
 "SearchTerm1": "API testing",
 "SearchTerm2": "API client",
 "SearchTerm3": "REST",
 "SearchTerm4": "GraphQL",
 "SearchTerm5": "gRPC",
 "SearchTerm6": "SQL sandbox",
 "SearchTerm7": "mock server",
}

# (source file, headline, caption)
SHOTS = [
 ("sql-request.png",       "Test SQL queries next to your APIs",        "A SQL request with bound parameters, a results table and the connection status, in the same collection as your API requests."),
 ("sql-inherited.png",     "One connection for a whole folder",         "SQL requests inherit the connection from their folder or collection; switch environment to run the same query on test or staging."),
 ("proto-graphql.png",     "GraphQL, gRPC, WebSocket, SSE and more",    "A GraphQL request with its schema explorer and a pretty-printed response; gRPC, WebSocket, SSE and TCP requests sit in the same collection."),
 ("request-sent.png",      "See exactly what was sent",                 "The Request tab shows the real request on the wire, with secrets masked and a one-click copy as curl."),
 ("runner.png",            "Run a collection and check every assertion", "The runner executes a whole collection or folder against an environment and lists each request, status, time and test result."),
 ("mocks.png",             "Mock servers with a live request log",      "Start a mock server from a collection and watch each request, the route that matched and the response served."),
 ("oauth.png",             "OAuth 2.0 and OpenID Connect built in",     "Get, refresh and inspect tokens: header, claims and expiry are decoded for you, and ID tokens are validated at login."),
 ("variables-resolved.png","Variables you can reason about",            "See which scope wins for every variable, what it shadows, and where a value is defined or missing."),
]

# ---------------------------------------------------------------- rendering helpers
def b64(path):
    return "data:image/png;base64," + base64.b64encode(open(path, "rb").read()).decode()

def icon(full_bleed=False):
    s = ICON_SVG
    if full_bleed:
        s = s.replace('rx="112"', 'rx="0"')
    return s.replace('width="512" height="512"', 'width="100%" height="100%"', 1)

def render(html, w, h, out):
    d = tempfile.mkdtemp()
    try:
        page = os.path.join(d, "p.html")
        open(page, "w").write(f"<!doctype html><meta charset=utf-8><style>html,body{{margin:0;width:{w}px;height:{h}px;overflow:hidden;font-family:{FONT}}}</style>{html}")
        subprocess.run(["google-chrome", "--headless=new", f"--user-data-dir={d}/profile", "--no-first-run", "--hide-scrollbars",
                        "--force-device-scale-factor=1", f"--window-size={w},{h}", f"--screenshot={out}", f"file://{page}"],
                       check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=90)
    finally:
        shutil.rmtree(d, ignore_errors=True)
    from struct import unpack
    got = unpack(">II", open(out, "rb").read(24)[16:24])
    assert got == (w, h), (out, got)

BG = "background:linear-gradient(135deg,#0a1a36,#1f5fd0)"

def screenshot_page(src, headline):
    path = os.path.join(SHOTS_SRC, src)
    from struct import unpack
    w, h = unpack(">II", open(path, "rb").read(24)[16:24])
    k = min(1.0, 1500 / w, 830 / h)          # never enlarged
    return f"""<div style="{BG};width:1920px;height:1080px;position:relative;color:#fff">
      <div style="position:absolute;left:96px;top:52px;display:flex;align-items:center;gap:24px">
        <div style="width:84px;height:84px">{icon()}</div>
        <div style="font-size:60px;font-weight:bold">{headline}</div></div>
      <img src="{b64(path)}" style="position:absolute;left:{(1920-w*k)/2}px;top:{170+(840-h*k)/2}px;width:{w*k}px;height:{h*k}px;
        border-radius:12px;box-shadow:0 24px 60px rgba(0,0,0,.55)"></div>"""

def promo(w, h, title=96, sub=48, tag=None):
    s = h * 0.62
    return f"""<div style="{BG};width:{w}px;height:{h}px;position:relative;color:#fff">
      <div style="position:absolute;left:{h*0.12}px;top:{(h-s)/2}px;width:{s}px;height:{s}px">{icon()}</div>
      <div style="position:absolute;left:{h*0.12*2+s}px;top:0;height:{h}px;display:flex;flex-direction:column;justify-content:center">
        <div style="font-size:{title}px;font-weight:bold">Lighthouse</div>
        <div style="font-size:{sub}px;margin-top:{sub*0.3}px">API testing + SQL query sandbox</div>
        {f'<div style="font-size:{sub*0.62}px;margin-top:{sub*0.5}px;color:#ffd84a">{tag}</div>' if tag else ''}</div></div>"""

def stacked(w, h):
    s = min(w, h) * 0.46
    return f"""<div style="{BG};width:{w}px;height:{h}px;color:#fff;display:flex;flex-direction:column;align-items:center;justify-content:center;text-align:center">
      <div style="width:{s}px;height:{s}px">{icon()}</div>
      <div style="font-size:{w*0.085}px;font-weight:bold;margin-top:{h*0.04}px">Lighthouse</div>
      <div style="font-size:{w*0.04}px;margin-top:{h*0.015}px;padding:0 {w*0.06}px">API testing + SQL query sandbox</div></div>"""

def main():
    shutil.rmtree(OUT, ignore_errors=True); shutil.rmtree(os.path.join(HERE, "listing-text-only"), ignore_errors=True)
    os.makedirs(OUT)
    files = {}
    # logos: square ones are the icon full-bleed (opaque, no transparent corners)
    for n in (300, 1080):
        render(f'<div style="width:{n}px;height:{n}px">{icon(True)}</div>', n, n, os.path.join(ASSETS, f"StoreLogo{n}x{n}.png"))
    files["StoreLogo300x300"] = "StoreLogo300x300.png"; files["StoreLogo1080x1080"] = "StoreLogo1080x1080.png"
    render(f"""<div style="{BG};width:720px;height:1080px;color:#fff;display:flex;flex-direction:column;align-items:center;justify-content:center;text-align:center">
      <div style="width:460px;height:460px">{icon()}</div>
      <div style="font-size:86px;font-weight:bold;margin-top:56px">Lighthouse</div>
      <div style="font-size:42px;margin-top:20px;padding:0 50px">API testing +<br>SQL query sandbox</div></div>""", 720, 1080, os.path.join(ASSETS, "StoreLogo720x1080.png"))
    files["StoreLogo720x1080"] = "StoreLogo720x1080.png"
    # promo art
    render(promo(1920, 1080, 150, 72, "HTTP \u00b7 GraphQL \u00b7 gRPC \u00b7 WebSocket \u00b7 MQTT \u00b7 MCP \u00b7 SQL"), 1920, 1080, os.path.join(ASSETS, "PromoImage1920x1080.png"))
    render(promo(2400, 1200, 170, 80, "HTTP \u00b7 GraphQL \u00b7 gRPC \u00b7 WebSocket \u00b7 MQTT \u00b7 MCP \u00b7 SQL"), 2400, 1200, os.path.join(ASSETS, "PromoImage2400x1200.png"))
    render(f'<div style="width:358px;height:358px">{icon(True)}</div>', 358, 358, os.path.join(ASSETS, "OptionalPromo358x358.png"))
    render(stacked(1000, 800), 1000, 800, os.path.join(ASSETS, "OptionalPromo1000x800.png"))
    render(promo(414, 180, 40, 17), 414, 180, os.path.join(ASSETS, "OptionalPromo414x180.png"))
    files.update({"PromoImage1920x1080": "PromoImage1920x1080.png", "PromoImage2400x1200": "PromoImage2400x1200.png",
                  "OptionalPromo358x358": "OptionalPromo358x358.png", "OptionalPromo1000x800": "OptionalPromo1000x800.png",
                  "OptionalPromo414x180": "OptionalPromo414x180.png"})
    # screenshots (1920x1080, the app window shown at its real size)
    for i, (src, head, cap) in enumerate(SHOTS, 1):
        rel = f"{i:02d}-{os.path.splitext(src)[0]}.png"
        render(screenshot_page(src, head), 1920, 1080, os.path.join(OUT, rel))
        files[f"DesktopScreenshot{i}"] = rel
        assert len(cap) <= 200
        TEXT[f"DesktopScreenshotCaption{i}"] = cap
    # the CSV: the template with the en-us column filled (BOM and CRLF kept, as Partner Center wrote it)
    rows = list(csv.reader(open(os.path.join(HERE, "listingData.template.csv"), encoding="utf-8-sig", newline="")))
    seen = set()
    for r in rows[1:]:
        if r and r[0] in files: r[4] = files[r[0]]; seen.add(r[0])
        elif r and r[0] in TEXT: r[4] = TEXT[r[0]]; seen.add(r[0])
        else: continue
        r[3] = r[4]        # the "default" column carries the same values as en-us
    for r in rows[1:]:
        if r and r[4] and not r[3]: r[3] = r[4]      # template values such as OverrideLogosForWin10=False too
    missing = (set(files) | set(TEXT)) - seen
    assert not missing, missing
    limits = {"Title": 200, "ShortTitle": 50, "Description": 10000, "ReleaseNotes": 1500, "ShortDescription": 1000, "CopyrightTrademarkInformation": 200}
    for r in rows[1:]:
        if r and r[0] in limits: assert len(r[4]) <= limits[r[0]], (r[0], len(r[4]))
        if r and r[0].startswith(("Feature", "SearchTerm", "MinimumHardwareReq", "RecommendedHardwareReq")): assert len(r[4]) <= (200 if r[0].startswith("Feature") else 100) if not r[0].startswith("SearchTerm") else len(r[4]) <= 30, r[0]
    def write(path, rows):
        buf = io.StringIO(); csv.writer(buf, lineterminator="\r\n").writerows(rows)
        with open(path, "w", encoding="utf-8-sig", newline="") as f:
            f.write(buf.getvalue()[:-2])          # like Partner Center's own file: no line break after the last row
    write(os.path.join(OUT, "listingData-9PJMGHPS7DM2.csv"), rows)
    # the same without any image path: texts only, to import first when the full file is refused (add the images in the portal)
    textonly = [list(r) for r in rows]
    for r in textonly[1:]:
        if r and r[0] in files: r[3] = r[4] = ""
    os.makedirs(os.path.join(HERE, "listing-text-only"), exist_ok=True)
    write(os.path.join(HERE, "listing-text-only", "listingData-9PJMGHPS7DM2.csv"), textonly)
    print("ok:", len(files), "image fields,", len(TEXT) - len(SHOTS), "text fields,", len(SHOTS), "captions")

main()
