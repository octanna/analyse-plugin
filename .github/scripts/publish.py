"""Uploads a GitHub release to Modrinth and writes SpigotMC notes.

Modrinth is skipped until its secret and project variable are both set. Versions
that already exist are skipped, so a failed run can be run again.
"""
import json
import os
import re
import sys
import urllib.error
import urllib.request
import uuid

MODRINTH = "https://api.modrinth.com/v2"
AGENT = "octanna/analyse-plugin (https://useanalyse.com)"

# Jar name -> Modrinth loaders.
MODRINTH_JARS = {
    "paper": ["paper", "purpur"],
    "folia": ["folia"],
    "velocity": ["velocity"],
    "bungeecord": ["bungeecord"],
}


def request(url, data=None, headers=None):
    req = urllib.request.Request(url, data=data, headers={"User-Agent": AGENT, **(headers or {})})
    try:
        with urllib.request.urlopen(req, timeout=60) as res:
            body = res.read()
    except urllib.error.HTTPError as e:
        if e.code == 404 and data is None:
            return None
        sys.exit(f"HTTP {e.code}: {e.read().decode(errors='replace')[:500]}")
    return json.loads(body) if body else {}


def multipart(parts):
    """parts: (field, filename or None, content type, bytes)."""
    boundary = uuid.uuid4().hex
    out = b""
    for field, filename, kind, content in parts:
        name = f'name="{field}"' + (f'; filename="{filename}"' if filename else "")
        out += f"--{boundary}\r\nContent-Disposition: form-data; {name}\r\nContent-Type: {kind}\r\n\r\n".encode()
        out += content + b"\r\n"
    out += f"--{boundary}--\r\n".encode()
    return out, f"multipart/form-data; boundary={boundary}"


def read(path):
    with open(path, "rb") as f:
        return f.read()


def at_least(version, minimum):
    return tuple(int(n) for n in re.findall(r"\d+", version)) >= minimum


def modrinth(dist, version, changelog):
    token, project = os.environ.get("MODRINTH_TOKEN"), os.environ.get("MODRINTH_PROJECT")
    if not (token and project):
        print("Modrinth: skipped, MODRINTH_TOKEN or MODRINTH_PROJECT is not set")
        return
    auth = {"Authorization": token}
    info = request(f"{MODRINTH}/project/{project}", headers=auth)
    if info is None:
        sys.exit(f"Modrinth: no project called {project}")
    existing = {v["version_number"] for v in request(f"{MODRINTH}/project/{info['id']}/version", headers=auth)}
    games = [v["version"] for v in request(f"{MODRINTH}/tag/game_version")
             if v["version_type"] == "release" and at_least(v["version"], (1, 21))]

    for platform, loaders in MODRINTH_JARS.items():
        number = f"{version}+{platform}"
        if number in existing:
            print(f"Modrinth: {number} is already there")
            continue
        jar = f"analyse-{platform}.jar"
        data = {
            "project_id": info["id"],
            "version_number": number,
            "name": f"Analyse {version} ({platform})",
            "changelog": changelog,
            "version_type": "release",
            "loaders": loaders,
            "game_versions": games,
            "dependencies": [],
            "featured": False,
            "file_parts": ["jar"],
            "primary_file": "jar",
        }
        body, kind = multipart([
            ("data", None, "application/json", json.dumps(data).encode()),
            ("jar", jar, "application/java-archive", read(f"{dist}/{jar}")),
        ])
        request(f"{MODRINTH}/version", body, {**auth, "Content-Type": kind})
        print(f"Modrinth: uploaded {number}")


def bbcode(markdown):
    text = re.sub(r"\*\*(.+?)\*\*", r"[B]\1[/B]", markdown.replace("\r", ""))
    text = re.sub(r"`([^`]+)`", r"[ICODE]\1[/ICODE]", text)
    text = re.sub(r"(?m)(?:^- .*(?:\n|$))+",
                  lambda m: "[LIST]\n" + re.sub(r"(?m)^- ", "[*]", m[0].rstrip()) + "\n[/LIST]\n", text)
    return text.strip()


def main(dist):
    version = os.environ["TAG"].removeprefix("v")
    changelog = read(f"{dist}/changelog.md").decode().strip()
    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary:
        with open(summary, "a") as f:
            f.write(f"## SpigotMC update {version}\n\nPost this by hand:\n\n```\n{bbcode(changelog)}\n```\n")
    modrinth(dist, version, changelog)


if __name__ == "__main__":
    main(sys.argv[1])
