#!/usr/bin/env python3
"""Open an fdroiddata merge request for a release that changes the secp256k1-kmp build.

F-Droid builds secp256k1-kmp's native library from source, through the
Secp256k1Kmp srclib pinned in each build entry of the app's fdroiddata recipe.
For an ordinary release fdroidbot copies the newest entry forward, changing
only versionName, versionCode and commit. When a release moves to another
secp256k1-kmp version, that copy keeps the old srclib pin (and the old NDK and
CMake): it builds, but its APK no longer matches the one on the GitHub release,
so F-Droid refuses to publish it. The same happens when a release starts or
stops applying .github/secp256k1-randomize.patch, which is a prebuild step in
the recipe. This script writes the entry the copy should have been and opens
the merge request for it.

Everything it changes is read from a source, never typed in:

  versionName, versionCode     app/build.gradle.kts at the tag
  commit                       the commit the tag points to
  Secp256k1Kmp@v<version>      gradle/libs.versions.toml at the tag
  ndk, sdkmanager "cmake;..."  secp256k1-kmp's gradle/libs.versions.toml
                               at that version (0.26.0 or later)
  the randomize patch step     whether the tag has the patch file

The rest of the entry (sudo, prebuild, build) is copied from the newest one,
after checking that its two source patches still find what they patch. When
the newest entry already pins the tag's secp256k1-kmp version and agrees with
it on the randomize patch, the script does nothing and leaves the release to fdroidbot.

Usage:
  python3 .github/fdroid_mr.py v4.2.0            # open the MR if one is needed
  python3 .github/fdroid_mr.py v4.2.0 --dry-run  # print the change, touch nothing

Opening the MR needs GITLAB_TOKEN, a GitLab personal access token with the api
scope whose owner has a fork of fdroid/fdroiddata (FDROIDDATA_FORK, default
gorunjinian/fdroiddata). Reading needs no token. Standard library only.
"""

from __future__ import annotations

import argparse
import difflib
import json
import os
import re
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import dataclass

GITLAB_API = "https://gitlab.com/api/v4"
UPSTREAM = "fdroid/fdroiddata"
DEFAULT_FORK = "gorunjinian/fdroiddata"
RECIPE_PATH = "metadata/com.gorunjinian.metrovault.yml"
SRCLIB = "Secp256k1Kmp"
SECP_RAW = "https://raw.githubusercontent.com/ACINQ/secp256k1-kmp/refs/tags/v{version}/{path}"
USER_AGENT = "fdroid-mr-script"
# The release build applies this file to secp256k1-kmp too, and would have failed
# before this script runs if it no longer fitted. Prebuild runs in app/.
RANDOMIZE_PATCH = ".github/secp256k1-randomize.patch"
RANDOMIZE_STEP = f"      - git -C $${SRCLIB}$$ apply < ../{RANDOMIZE_PATCH}"


class Fail(Exception):
    """A reason to stop, printed as is."""


@dataclass(frozen=True)
class Release:
    tag: str
    version_name: str
    version_code: int
    commit: str
    secp_version: str
    randomize_patch: bool  # the tag has RANDOMIZE_PATCH


@dataclass(frozen=True)
class Pins:
    """What secp256k1-kmp's build files pin at one version."""

    secp_version: str
    ndk: str
    cmake: str


@dataclass(frozen=True)
class Update:
    recipe: str
    srclib_from: str
    ndk_from: str
    cmake_from: str
    patch_from: bool  # the entry it was copied from had RANDOMIZE_STEP
    replaced: bool  # True when an entry for this versionCode was already there


# ---------------------------------------------------------------- reading


def one(pattern: str, text: str, what: str, flags: int = re.M) -> str:
    found = re.findall(pattern, text, flags)
    if len(found) != 1:
        raise Fail(f"Expected exactly one {what}, found {len(found)}.")
    return found[0]


def git(*args: str) -> str:
    result = subprocess.run(
        ["git", *args], capture_output=True, text=True, encoding="utf-8"
    )
    if result.returncode != 0:
        raise Fail(f"git {' '.join(args)} failed: {result.stderr.strip()}")
    return result.stdout


def read_release(tag: str) -> Release:
    try:
        commit = git("rev-parse", "--verify", "--quiet", f"{tag}^{{commit}}").strip()
    except Fail:
        raise Fail(f"There is no tag {tag} in this repository.") from None
    gradle = git("show", f"{commit}:app/build.gradle.kts")
    catalog = git("show", f"{commit}:gradle/libs.versions.toml")
    name = one(r'^\s*versionName\s*=\s*"([^"]+)"\s*$', gradle, "versionName in app/build.gradle.kts")
    code = one(r"^\s*versionCode\s*=\s*(\d+)\s*$", gradle, "versionCode in app/build.gradle.kts")
    secp = one(r'^secp256k1\s*=\s*"([^"]+)"\s*$', catalog, "secp256k1 version in gradle/libs.versions.toml")
    # The recipe's Binaries URL and UpdateCheckMode both assume tag v<versionName>.
    if tag != f"v{name}":
        raise Fail(f"Tag {tag} does not match versionName {name} (expected v{name}).")
    patch = bool(git("ls-tree", "--name-only", "--full-tree", commit, RANDOMIZE_PATCH).strip())
    return Release(tag, name, int(code), commit, secp, patch)


def http(method: str, url: str, headers: dict | None = None, body: dict | None = None):
    """Returns (status, body text); HTTP errors come back as their status."""
    data = json.dumps(body).encode() if body is not None else None
    request = urllib.request.Request(url, data=data, method=method)
    request.add_header("User-Agent", USER_AGENT)
    if data is not None:
        request.add_header("Content-Type", "application/json")
    for key, value in (headers or {}).items():
        request.add_header(key, value)
    try:
        with urllib.request.urlopen(request, timeout=60) as response:
            text = "" if method == "HEAD" else response.read().decode("utf-8")
            return response.status, text
    except urllib.error.HTTPError as error:
        return error.code, error.read().decode("utf-8", "replace")


def fetch(url: str) -> str:
    status, text = http("GET", url)
    if status != 200:
        raise Fail(f"GET {url} returned {status}.")
    return text


def read_pins(secp_version: str) -> Pins:
    def source(path: str) -> str:
        return fetch(SECP_RAW.format(version=secp_version, path=path))

    root = source("build.gradle.kts")
    declared = one(r'^\s*version\s*=\s*"([^"]+)"', root, "version in secp256k1-kmp's build.gradle.kts")
    if declared != secp_version:
        raise Fail(f"secp256k1-kmp tag v{secp_version} declares version {declared}.")

    android = source("jni/android/build.gradle.kts")
    for use in ("ndkVersion = libs.versions.android.ndk.get()", "version = libs.versions.android.cmake.get()"):
        if use not in android:
            raise Fail(
                f"secp256k1-kmp v{secp_version}: jni/android/build.gradle.kts no longer has "
                f"`{use}`, so its version catalog may not hold the NDK and CMake it builds with."
            )
    catalog = source("gradle/libs.versions.toml")
    ndk = one(r'^android-ndk\s*=\s*"([^"]+)"', catalog, "android-ndk in secp256k1-kmp's gradle/libs.versions.toml")
    cmake = one(r'^android-cmake\s*=\s*"([^"]+)"', catalog, "android-cmake in secp256k1-kmp's gradle/libs.versions.toml")

    # The two prebuild patches copied from the newest entry. Each would be a
    # silent no-op if upstream renamed what it keys on, and the APK would then
    # stop matching the release build.
    native = source("native/build.gradle.kts")
    if native.count("-DBUILD_SHARED_LIBS=OFF") != 1:
        raise Fail(
            f"secp256k1-kmp v{secp_version}: the compact-table sed keys on "
            "-DBUILD_SHARED_LIBS=OFF in native/build.gradle.kts, which no longer "
            "occurs exactly once. Update the recipe and .github/reproducible-build.sh by hand."
        )
    cmake_lists = source("jni/android/src/main/CMakeLists.txt")
    if not re.search(r"add_library\(\s*secp256k1-jni\s", cmake_lists):
        raise Fail(
            f"secp256k1-kmp v{secp_version}: the build-id patch names the CMake target "
            "secp256k1-jni, which jni/android/src/main/CMakeLists.txt no longer defines. "
            "Update the recipe and .github/reproducible-build.sh by hand."
        )
    return Pins(secp_version, ndk, cmake)


# --------------------------------------------------------------- planning


def scalar(value: str) -> str:
    """A YAML scalar as rewritemeta writes it: quoted only if it would read back as a number."""
    if re.fullmatch(r"[-+]?(\d+(\.\d*)?|\.\d+)([eE][-+]?\d+)?", value):
        return f"'{value}'"
    return value


def unquote(value: str) -> str:
    if len(value) >= 2 and value[0] == value[-1] and value[0] in "'\"":
        return value[1:-1]
    return value


def replace_one(text: str, pattern: str, value: str, what: str) -> str:
    """Replaces the second group of the one line matching pattern (prefix, old, suffix)."""
    new, count = re.subn(pattern, lambda m: m.group(1) + value + m.group(3), text, flags=re.M)
    if count != 1:
        raise Fail(f"Expected exactly one {what} line, found {count}; edit the recipe by hand.")
    return new


@dataclass(frozen=True)
class Entry:
    start: int  # index of its "  - versionName:" line
    end: int  # index just past its last non-blank line

    def text(self, lines: list[str]) -> str:
        return "\n".join(lines[self.start : self.end])


def build_entries(lines: list[str]) -> list[Entry]:
    try:
        head = lines.index("Builds:")
    except ValueError:
        raise Fail("The recipe has no Builds: section.") from None
    stop = next(
        (i for i in range(head + 1, len(lines)) if lines[i] and not lines[i].startswith(" ")),
        len(lines),
    )
    starts = [i for i in range(head + 1, stop) if lines[i].startswith("  - ")]
    if not starts:
        raise Fail("The recipe's Builds: section is empty.")
    entries = []
    for k, start in enumerate(starts):
        end = starts[k + 1] if k + 1 < len(starts) else stop
        while end > start and not lines[end - 1].strip():
            end -= 1
        if not lines[start].startswith("  - versionName:"):
            raise Fail(f"Build entry at line {start + 1} does not start with versionName.")
        entries.append(Entry(start, end))
    return entries


def entry_field(text: str, key: str) -> str:
    return unquote(one(rf"^  [ -] {key}: (.*)$", text, f"{key} in a build entry").strip())


def entry_srclib(text: str) -> str:
    return one(rf"^      - {SRCLIB}@(\S+)$", text, f"{SRCLIB} srclib in a build entry")


def entry_cmake(text: str) -> str:
    return one(r'^      - sdkmanager "cmake;([^"]+)"$', text, 'sdkmanager "cmake;..." in a build entry')


def has_randomize_step(text: str) -> bool:
    return RANDOMIZE_STEP in text.split("\n")


def builds_same_library(entry: str, release: Release) -> bool:
    """Whether a build entry builds secp256k1-kmp the way the release did."""
    return (
        entry_srclib(entry) == f"v{release.secp_version}"
        and has_randomize_step(entry) == release.randomize_patch
    )


def set_randomize_step(entry: str, wanted: bool) -> str:
    """The entry with RANDOMIZE_STEP ahead of the mavenLocal() step, or without it."""
    lines = [line for line in entry.split("\n") if line != RANDOMIZE_STEP]
    if wanted:
        at = [i for i, line in enumerate(lines) if line.startswith("      - sed -i 's/mavenCentral()/")]
        if len(at) != 1:
            raise Fail(f"Expected exactly one mavenCentral() sed line, found {len(at)}; edit the recipe by hand.")
        lines.insert(at[0], RANDOMIZE_STEP)
    return "\n".join(lines)


def plan(recipe: str, release: Release, pins: Pins) -> Update | None:
    """The recipe with the release's build entry, or None when fdroidbot's copy will do."""
    if pins.secp_version != release.secp_version:
        raise Fail("Pins were read for a different secp256k1 version than the release uses.")
    lines = recipe.split("\n")
    entries = build_entries(lines)
    codes = [int(entry_field(e.text(lines), "versionCode")) for e in entries]
    if len(set(codes)) != len(codes):
        raise Fail("The recipe has two build entries with the same versionCode.")
    if codes != sorted(codes):
        raise Fail("The recipe's build entries are not in versionCode order.")

    if release.version_code in codes:
        index = codes.index(release.version_code)
        if builds_same_library(entries[index].text(lines), release):
            return None
        if index != len(entries) - 1:
            raise Fail(
                f"versionCode {release.version_code} is not the newest entry in the recipe; "
                "older entries are left alone."
            )
        base, replaced = entries[index], True
    elif release.version_code > codes[-1]:
        base, replaced = entries[-1], False
    else:
        raise Fail(
            f"versionCode {release.version_code} is older than the newest entry "
            f"({codes[-1]}) and has none of its own."
        )

    template = base.text(lines)
    if builds_same_library(template, release):
        return None

    entry = template
    entry = replace_one(entry, r"^(  - versionName: )(.*)()$", scalar(release.version_name), "versionName")
    entry = replace_one(entry, r"^(    versionCode: )(.*)()$", str(release.version_code), "versionCode")
    entry = replace_one(entry, r"^(    commit: )(.*)()$", release.commit, "commit")
    entry = replace_one(entry, rf"^(      - {SRCLIB}@)(\S+)()$", f"v{pins.secp_version}", "srclib")
    entry = replace_one(entry, r"^(    ndk: )(.*)()$", scalar(pins.ndk), "ndk")
    entry = replace_one(entry, r'^(      - sdkmanager "cmake;)([^"]+)(")$', pins.cmake, "sdkmanager cmake")
    entry = set_randomize_step(entry, release.randomize_patch)

    if replaced:
        lines[base.start : base.end] = entry.split("\n")
    else:
        lines[base.end : base.end] = ["", *entry.split("\n")]
    text = "\n".join(lines)

    current = int(one(r"^CurrentVersionCode: (\d+)$", text, "CurrentVersionCode"))
    if release.version_code >= current:
        text = replace_one(text, r"^(CurrentVersion: )(.*)()$", scalar(release.version_name), "CurrentVersion")
        text = replace_one(text, r"^(CurrentVersionCode: )(.*)()$", str(release.version_code), "CurrentVersionCode")

    return Update(
        recipe=text,
        srclib_from=entry_srclib(template),
        ndk_from=entry_field(template, "ndk"),
        cmake_from=entry_cmake(template),
        patch_from=has_randomize_step(template),
        replaced=replaced,
    )


def binaries_url(recipe: str, release: Release) -> str:
    url = one(r"^Binaries:\s*(\S+)", recipe, "Binaries URL")
    return url.replace("%v", release.version_name).replace("%c", str(release.version_code))


def binary_published(url: str, attempts: int = 6, wait: int = 10) -> bool:
    for attempt in range(attempts):
        status, _ = http("HEAD", url)
        if status == 200:
            return True
        if attempt + 1 < attempts:
            time.sleep(wait)
    return False


def describe(release: Release, pins: Pins, update: Update) -> str:
    def change(label: str, old: str, new: str) -> str:
        return f"- {label} `{old}` → `{new}`" if old != new else f"- {label} `{new}` unchanged"

    if update.srclib_from != f"v{pins.secp_version}":
        reason = f"moves to secp256k1-kmp v{pins.secp_version}"
    else:
        reason = "changes how it builds secp256k1-kmp"
    patch = ""
    if release.randomize_patch and not update.patch_from:
        patch = (
            f"\n- new `prebuild` step applying the app repo's `{RANDOMIZE_PATCH}`, which randomizes "
            "the libsecp256k1 context when it is created (side-channel hardening)"
        )
    elif update.patch_from and not release.randomize_patch:
        patch = f"\n- the `prebuild` step applying `{RANDOMIZE_PATCH}` is gone, as the file is"

    return f"""## Required

* [x] The app complies with the [inclusion criteria](https://f-droid.org/docs/Inclusion_Policy)
* [x] All related [fdroiddata](https://gitlab.com/fdroid/fdroiddata/issues) and [RFP issues](https://gitlab.com/fdroid/rfp/issues) have been referenced in this merge request (none for this update)
* [ ] Builds with `fdroid build` (relying on the MR pipeline)

## Strongly Recommended

* [x] The upstream app source code repo contains the app metadata _(summary/description/images/changelog/etc)_ in a [Fastlane](https://gitlab.com/snippets/1895688) or [Triple-T](https://gitlab.com/snippets/1901490) folder structure
* [x] Releases are tagged

---------------------

This build entry comes from the app's release workflow rather than the bot's copy-forward, because {release.tag} {reason}, whose native library F-Droid builds from source:

{change("srclib", f"{SRCLIB}@{update.srclib_from}", f"{SRCLIB}@v{pins.secp_version}")}
{change("NDK", update.ndk_from, pins.ndk)}
{change("CMake", update.cmake_from, pins.cmake)}{patch}

The NDK and CMake versions are the ones secp256k1-kmp pins in `gradle/libs.versions.toml` at the new tag, and the `prebuild` patches still apply there. The release APK was built in `fdroidserver:buildserver-trixie` from the same srclib, NDK and patches (`.github/reproducible-build.sh` in the app repo), so it should reproduce against `Binaries` as before.

If a `bot: Update Metro Vault to {release.version_code}` MR appears, this one supersedes it: the copied entry would build the library the old way and would not reproduce.
"""


# ----------------------------------------------------------------- GitLab


class GitLab:
    def __init__(self, token: str):
        self.headers = {"PRIVATE-TOKEN": token}

    def call(
        self,
        method: str,
        path: str,
        body: dict | None = None,
        missing_ok: bool = False,
        raw: bool = False,
    ):
        status, text = http(method, GITLAB_API + path, self.headers, body)
        if status == 401:
            raise Fail(
                "GitLab refused GITLAB_TOKEN (401). It may have expired: create a personal "
                "access token with the api scope and update the GITLAB_TOKEN secret."
            )
        if status == 404 and missing_ok:
            return None
        if status not in (200, 201):
            raise Fail(f"GitLab {method} {path} returned {status}: {text[:500]}")
        return text if raw else json.loads(text)


def project(path: str) -> str:
    return "/projects/" + urllib.parse.quote(path, safe="")


def open_merge_request(release: Release, pins: Pins, update: Update) -> None:
    token = os.environ.get("GITLAB_TOKEN")
    if not token:
        raise Fail("GITLAB_TOKEN is not set; it is needed to open the fdroiddata MR.")
    gitlab = GitLab(token)
    gitlab.call("GET", "/user")
    upstream = gitlab.call("GET", project(UPSTREAM))
    fork_path = os.environ.get("FDROIDDATA_FORK", DEFAULT_FORK)
    fork = gitlab.call("GET", project(fork_path))
    if (fork.get("forked_from_project") or {}).get("id") != upstream["id"]:
        raise Fail(f"{fork_path} is not a fork of {UPSTREAM}.")

    branch = f"metrovault-{release.version_name}"
    title = f"Update MetroVault to {release.version_name} ({release.version_code})"
    query = urllib.parse.urlencode({"state": "opened", "source_branch": branch})
    for mr in gitlab.call("GET", f"/projects/{upstream['id']}/merge_requests?{query}"):
        if mr["source_project_id"] == fork["id"]:
            print(f"An MR is already open: {mr['web_url']}")
            return

    quoted_branch = urllib.parse.quote(branch, safe="")
    if gitlab.call("GET", f"/projects/{fork['id']}/repository/branches/{quoted_branch}", missing_ok=True):
        # Left by an earlier run that failed before opening the MR: reuse it only
        # if it holds exactly this change.
        file_path = urllib.parse.quote(RECIPE_PATH, safe="")
        held = gitlab.call(
            "GET",
            f"/projects/{fork['id']}/repository/files/{file_path}/raw?ref={quoted_branch}",
            raw=True,
        )
        if held != update.recipe:
            raise Fail(
                f"Branch {branch} already exists on {fork_path} with a different recipe. "
                "Delete it there and run this again."
            )
        print(f"Reusing branch {branch} on {fork_path}.")
    else:
        gitlab.call(
            "POST",
            f"/projects/{fork['id']}/repository/commits",
            {
                "branch": branch,
                "start_branch": upstream["default_branch"],
                "start_project": upstream["id"],
                "commit_message": title,
                "actions": [{"action": "update", "file_path": RECIPE_PATH, "content": update.recipe}],
            },
        )
        print(f"Pushed {branch} to {fork_path}.")

    mr = gitlab.call(
        "POST",
        f"/projects/{fork['id']}/merge_requests",
        {
            "source_branch": branch,
            "target_branch": upstream["default_branch"],
            "target_project_id": upstream["id"],
            "title": title,
            "description": describe(release, pins, update),
            "remove_source_branch": True,
            "allow_collaboration": True,
            "squash": True,
        },
    )
    print(f"Opened {mr['web_url']}")


# ------------------------------------------------------------------- main


def main() -> int:
    sys.stdout.reconfigure(errors="replace")
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("tag", help="the release tag, e.g. v4.2.0")
    parser.add_argument("--dry-run", action="store_true", help="print the change and touch nothing")
    args = parser.parse_args()

    try:
        release = read_release(args.tag)
        print(
            f"{release.tag}: versionName {release.version_name}, versionCode {release.version_code}, "
            f"commit {release.commit}, secp256k1-kmp {release.secp_version}"
        )
        recipe = fetch(
            f"{GITLAB_API}{project(UPSTREAM)}/repository/files/"
            f"{urllib.parse.quote(RECIPE_PATH, safe='')}/raw?ref=master"
        )
        pins = read_pins(release.secp_version)
        print(f"secp256k1-kmp v{pins.secp_version} pins NDK {pins.ndk} and CMake {pins.cmake}.")

        update = plan(recipe, release, pins)
        if update is None:
            print(
                f"The recipe already builds {SRCLIB}@v{release.secp_version} as the release does: nothing to do, "
                "fdroidbot's copy-forward covers this release."
            )
            return 0

        print(
            f"{'Replacing' if update.replaced else 'Adding'} the build entry for versionCode "
            f"{release.version_code}: {SRCLIB}@{update.srclib_from} -> v{pins.secp_version}, "
            f"NDK {update.ndk_from} -> {pins.ndk}, CMake {update.cmake_from} -> {pins.cmake}, "
            f"randomize patch {update.patch_from} -> {release.randomize_patch}."
        )
        sys.stdout.writelines(
            difflib.unified_diff(
                recipe.splitlines(keepends=True),
                update.recipe.splitlines(keepends=True),
                f"a/{RECIPE_PATH}",
                f"b/{RECIPE_PATH}",
            )
        )

        url = binaries_url(recipe, release)
        if args.dry_run:
            published = http("HEAD", url)[0] == 200
            print(f"\nRelease APK {url}: {'published' if published else 'NOT published yet'}.")
            print("\n--- MR description ---\n" + describe(release, pins, update))
            return 0
        # F-Droid's pipeline compares its build to this APK, so it must exist first.
        if not binary_published(url):
            raise Fail(f"The release APK is not published at {url}.")
        open_merge_request(release, pins, update)
        return 0
    except Fail as reason:
        print(f"error: {reason}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
