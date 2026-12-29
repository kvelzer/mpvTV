#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 kvelzer and contributors
"""Validate authored ASS/SSA input and oracle declarations; never render them."""

import argparse
import hashlib
import json
from pathlib import Path
import re
import sys


TIME_RE = re.compile(r"^(\d+):(\d{2}):(\d{2})\.(\d{2})$")
TAG_NAME_RE = re.compile(r"[1-4]?[A-Za-z]+")
KARAOKE_RE = re.compile(r"\{\\(k|K|kf|ko)(\d+)\}")
BLOCK_RE = re.compile(r"\{([^{}]*)\}")


class Checks:
    def __init__(self):
        self.count = 0

    def equal(self, actual, expected, label):
        self.count += 1
        if actual != expected:
            raise AssertionError(
                f"{label}\nexpected: {expected!r}\n  actual: {actual!r}"
            )

    def true(self, condition, label):
        self.count += 1
        if not condition:
            raise AssertionError(label)


def sha256(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def timestamp_ms(value):
    match = TIME_RE.fullmatch(value)
    if not match:
        raise ValueError(f"invalid centisecond timestamp: {value!r}")
    hours, minutes, seconds, centiseconds = map(int, match.groups())
    if minutes >= 60 or seconds >= 60:
        raise ValueError(f"non-normalized timestamp: {value!r}")
    return ((hours * 60 + minutes) * 60 + seconds) * 1000 + centiseconds * 10


def split_record(prefix, line, fields):
    payload = line[len(prefix):].lstrip()
    values = payload.split(",", len(fields) - 1)
    if len(values) != len(fields):
        raise ValueError(f"wrong {prefix.strip()} field count: {line!r}")
    return dict(zip(fields, values))


def parse_tag_string(value):
    """Return (name, argument) pairs, retaining tag spelling and arguments."""
    tags = []
    cursor = 0
    while cursor < len(value):
        if value[cursor] != "\\":
            cursor += 1
            continue
        if value.startswith("\\fn", cursor):
            name = "fn"
            argument_start = cursor + 3
        else:
            match = TAG_NAME_RE.match(value, cursor + 1)
            if not match:
                cursor += 1
                continue
            name = match.group(0)
            argument_start = match.end()
        if name == "t" and argument_start < len(value) and value[argument_start] == "(":
            argument_end = value.find(")", argument_start + 1)
            if argument_end < 0:
                raise ValueError(f"unterminated transform: {value!r}")
            argument = value[argument_start + 1:argument_end]
            cursor = argument_end + 1
        else:
            next_tag = value.find("\\", argument_start)
            argument_end = len(value) if next_tag < 0 else next_tag
            argument = value[argument_start:argument_end]
            cursor = argument_end
        tags.append((name, argument))
    return tags


def override_tags(text):
    result = []
    for block_index, match in enumerate(BLOCK_RE.finditer(text)):
        for name, argument in parse_tag_string(match.group(1)):
            result.append({"block": block_index, "name": name, "argument": argument})
    return result


def plain_text(text):
    return BLOCK_RE.sub("", text)


def parse_document(path):
    text = path.read_bytes().decode("utf-8")
    section = None
    style_fields = None
    event_fields = None
    styles = {}
    events = []
    script_info = {}
    style_section = None

    for raw_line in text.splitlines():
        line = raw_line.strip()
        if not line or line.startswith(";"):
            continue
        if line.startswith("[") and line.endswith("]"):
            section = line[1:-1]
            if section in ("V4+ Styles", "V4 Styles"):
                style_section = section
            continue
        if section == "Script Info" and ":" in line:
            key, value = line.split(":", 1)
            script_info[key.strip()] = value.strip()
        elif section in ("V4+ Styles", "V4 Styles"):
            if line.startswith("Format:"):
                style_fields = [item.strip() for item in line[len("Format:"):].split(",")]
            elif line.startswith("Style:"):
                if style_fields is None:
                    raise ValueError(f"style before Format in {path}")
                style = split_record("Style:", line, style_fields)
                if style["Name"] in styles:
                    raise ValueError(f"duplicate style {style['Name']!r} in {path}")
                styles[style["Name"]] = style
        elif section == "Events":
            if line.startswith("Format:"):
                event_fields = [item.strip() for item in line[len("Format:"):].split(",")]
            elif line.startswith("Dialogue:"):
                if event_fields is None:
                    raise ValueError(f"dialogue before Format in {path}")
                fields = split_record("Dialogue:", line, event_fields)
                events.append({
                    "fields": fields,
                    "start_ms": timestamp_ms(fields["Start"]),
                    "end_ms": timestamp_ms(fields["End"]),
                    "plain_text": plain_text(fields["Text"]),
                    "override_tags": override_tags(fields["Text"]),
                })

    if style_fields is None or event_fields is None or style_section is None:
        raise ValueError(f"missing style/event declarations in {path}")
    return {
        "script_info": script_info,
        "style_section": style_section,
        "style_fields": style_fields,
        "styles": styles,
        "event_fields": event_fields,
        "events": events,
    }


def karaoke_segments(event):
    text = event["fields"]["Text"]
    matches = list(KARAOKE_RE.finditer(text))
    segments = []
    elapsed_ms = 0
    for index, match in enumerate(matches):
        segment_end = matches[index + 1].start() if index + 1 < len(matches) else len(text)
        segment_text = plain_text(text[match.end():segment_end])
        duration_cs = int(match.group(2))
        duration_ms = duration_cs * 10
        segments.append({
            "tag": match.group(1),
            "duration_cs": duration_cs,
            "text": segment_text,
            "start_ms": event["start_ms"] + elapsed_ms,
            "end_ms": event["start_ms"] + elapsed_ms + duration_ms,
        })
        elapsed_ms += duration_ms
    return segments


def transform_declarations(event):
    declarations = []
    for tag in event["override_tags"]:
        if tag["name"] != "t":
            continue
        parts = tag["argument"].split(",")
        if len(parts) < 3 or not parts[0].isdigit() or not parts[1].isdigit():
            raise ValueError(f"unsupported authored transform declaration: {tag['argument']!r}")
        start_offset_ms = int(parts[0])
        end_offset_ms = int(parts[1])
        if len(parts) >= 4:
            acceleration = parts[2]
            target = ",".join(parts[3:])
        else:
            acceleration = "1"
            target = ",".join(parts[2:])
        declarations.append({
            "start_offset_ms": start_offset_ms,
            "end_offset_ms": end_offset_ms,
            "acceleration": acceleration,
            "start_ms": event["start_ms"] + start_offset_ms,
            "end_ms": event["start_ms"] + end_offset_ms,
            "target_tags": [list(item) for item in parse_tag_string(target)],
        })
    return declarations


def validate_provenance(fixtures, oracle, provenance, checks):
    authored = provenance["authored_fixture_text"]
    checks.equal(authored["license"], "CC0-1.0", "authored text license")
    checks.equal(authored["documents"], sorted(oracle["documents"]), "authored document inventory")
    checks.true("independently authored" in authored["statement"].lower(), "authorship statement")
    checks.true("CC0-1.0" in authored["statement"], "CC0 dedication statement")
    license_path = fixtures / authored["license_file"]
    checks.equal(sha256(license_path), authored["license_sha256"], "CC0 license hash")
    checks.true("CC0 1.0 Universal" in license_path.read_text(encoding="utf-8"), "CC0 license identity")

    font_records = provenance["fonts"]
    checks.equal(len(font_records), 1, "one intentionally bundled font")
    families = {record["family"] for record in font_records}
    packaged_fonts = sorted(
        str(path.relative_to(fixtures))
        for path in (fixtures / "fonts").iterdir()
        if path.suffix.lower() in (".ttf", ".otf", ".ttc")
    )
    checks.equal(packaged_fonts, sorted(record["file"] for record in font_records), "font file inventory")
    for record in font_records:
        font_path = fixtures / record["file"]
        license_path = fixtures / record["license_file"]
        checks.equal(record["family"], "Rubik", "font family declaration")
        checks.equal(record["license"], "OFL-1.1", "font license declaration")
        checks.equal(font_path.stat().st_size, record["bytes"], "font byte count")
        checks.equal(sha256(font_path), record["sha256"], "font hash")
        checks.equal(sha256(license_path), record["license_sha256"], "font license hash")
        checks.equal(record["copyright"], "Copyright 2015 The Rubik Project Authors (https://github.com/googlefonts/rubik)", "font copyright provenance")
        checks.equal(record["upstream"]["repository"], "google/fonts", "font upstream repository")
        checks.equal(record["upstream"]["commit"], "096e136d61e4e0cf9aff11d38eb2cc73c07381b1", "font upstream pin")
        checks.equal(record["upstream"]["source_file"], "Rubik[wght].ttf", "font upstream source file")
        checks.equal(record["upstream"]["source_sha256"], "7243c68abd1b9aee3c4a8143bfd119d72e44fb2eb7d64feef21e86f19f00fc39", "font upstream source hash")
        checks.true(record["upstream"]["url"].startswith("https://raw.githubusercontent.com/google/fonts/096e136d61e4e0cf9aff11d38eb2cc73c07381b1/"), "font URL contains source pin")
        checks.equal(record["derivation"]["tool"], "fonttools==4.60.1", "font derivation tool")
        checks.equal(record["derivation"]["weight"], 400, "font static weight")
        checks.equal(record["derivation"]["recipe"], "scripts/fonts/derive-rubik.py --output <temporary-output>", "font derivation recipe")
    return families


def validate_document(name, expected, parsed, checks):
    checks.equal(parsed["script_info"], expected["script_info"], f"{name}: script info")
    checks.equal(parsed["style_section"], expected["style_section"], f"{name}: style section")
    checks.equal(parsed["style_fields"], expected["style_fields"], f"{name}: style format")
    checks.equal(parsed["styles"], expected["styles"], f"{name}: complete styles")
    checks.equal(parsed["event_fields"], expected["event_fields"], f"{name}: event format")
    checks.equal(len(parsed["events"]), len(expected["events"]), f"{name}: event count")

    ids = []
    actual_karaoke = []
    actual_transforms = []
    actual_tag_names = set()
    font_references = {style["Fontname"] for style in parsed["styles"].values()}
    for index, (event, event_expected) in enumerate(zip(parsed["events"], expected["events"])):
        event_id = event_expected["id"]
        ids.append(event_id)
        checks.equal(event["fields"], event_expected["fields"], f"{name}/{event_id}: fields")
        checks.equal(event["start_ms"], event_expected["start_ms"], f"{name}/{event_id}: exact start")
        checks.equal(event["end_ms"], event_expected["end_ms"], f"{name}/{event_id}: exact end")
        checks.true(event["start_ms"] < event["end_ms"], f"{name}/{event_id}: positive interval")
        checks.true(event["fields"]["Style"] in parsed["styles"], f"{name}/{event_id}: style reference")
        checks.equal(event["plain_text"], event_expected["plain_text"], f"{name}/{event_id}: plain text")
        checks.equal(event["override_tags"], event_expected["override_tags"], f"{name}/{event_id}: override declarations")
        for tag in event["override_tags"]:
            actual_tag_names.add(tag["name"])
            if tag["name"] == "fn":
                font_references.add(tag["argument"])
        for segment in karaoke_segments(event):
            segment["event_id"] = event_id
            actual_karaoke.append(segment)
            checks.true(segment["end_ms"] <= event["end_ms"], f"{name}/{event_id}: karaoke inside cue")
        for declaration in transform_declarations(event):
            declaration["event_id"] = event_id
            actual_transforms.append(declaration)
            actual_tag_names.update(tag_name for tag_name, _ in declaration["target_tags"])
            checks.true(declaration["start_ms"] >= event["start_ms"], f"{name}/{event_id}: transform starts inside cue")
            checks.true(declaration["end_ms"] <= event["end_ms"], f"{name}/{event_id}: transform ends inside cue")

    checks.equal(len(ids), len(set(ids)), f"{name}: unique oracle event IDs")
    checks.equal(sorted(actual_tag_names), expected["required_override_tags"], f"{name}: required declaration coverage")
    checks.equal(actual_karaoke, expected["karaoke"], f"{name}: exact karaoke declarations and windows")
    checks.equal(actual_transforms, expected["transforms"], f"{name}: exact transform declarations and windows")

    for sample in expected["timing_samples"]:
        active = [
            event_expected["id"]
            for event, event_expected in zip(parsed["events"], expected["events"])
            if event["start_ms"] <= sample["at_ms"] < event["end_ms"]
        ]
        checks.equal(active, sample["active"], f"{name}: active cues at {sample['at_ms']} ms")
    return font_references, len(actual_tag_names)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("fixtures", type=Path)
    parser.add_argument("--result", type=Path)
    args = parser.parse_args()
    fixtures = args.fixtures.resolve()
    oracle = json.loads((fixtures / "oracle.json").read_text(encoding="utf-8"))
    provenance = json.loads((fixtures / "provenance.json").read_text(encoding="utf-8"))
    checks = Checks()

    actual_documents = sorted(
        path.name for path in fixtures.iterdir() if path.suffix.lower() in (".ass", ".ssa")
    )
    checks.equal(actual_documents, sorted(oracle["documents"]), "document inventory")
    checks.equal(oracle["interval_semantics"], "half-open: start_ms <= sample_ms < end_ms; active events retain file declaration order", "declared timing semantics")
    provenance_families = validate_provenance(fixtures, oracle, provenance, checks)

    referenced_families = set()
    event_count = 0
    timing_sample_count = 0
    karaoke_count = 0
    transform_count = 0
    override_tag_count = 0
    for name, expected in oracle["documents"].items():
        path = fixtures / name
        checks.equal(sha256(path), expected["sha256"], f"{name}: source hash")
        raw = path.read_bytes()
        checks.true(not raw.startswith(b"\xef\xbb\xbf"), f"{name}: no UTF-8 BOM")
        parsed = parse_document(path)
        expected_format = "ASS" if expected["script_info"]["ScriptType"] == "v4.00+" else "SSA"
        checks.equal(expected["format"], expected_format, f"{name}: format identity")
        families, tag_count = validate_document(name, expected, parsed, checks)
        referenced_families.update(families)
        event_count += len(parsed["events"])
        timing_sample_count += len(expected["timing_samples"])
        karaoke_count += len(expected["karaoke"])
        transform_count += len(expected["transforms"])
        override_tag_count += tag_count

    checks.equal(referenced_families, provenance_families, "all and only referenced fonts have provenance")

    result = {
        "status": "passed",
        "scope": "ASS/SSA input and oracle declarations only; no shaping or rasterization",
        "checks_passed": checks.count,
        "documents": len(oracle["documents"]),
        "events": event_count,
        "timing_samples": timing_sample_count,
        "override_tag_declarations": override_tag_count,
        "karaoke_segments": karaoke_count,
        "transforms": transform_count,
        "bundled_fonts": len(provenance_families),
    }
    if args.result:
        args.result.parent.mkdir(parents=True, exist_ok=True)
        args.result.write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")
    print(
        f"ASS/SSA host checks: {checks.count} passed; "
        f"{result['documents']} documents, {event_count} events, "
        f"{timing_sample_count} exact timing samples, "
        f"{override_tag_count} override declarations, "
        f"{karaoke_count} karaoke segments, {transform_count} transforms, "
        f"{len(provenance_families)} provenance-verified font"
    )


if __name__ == "__main__":
    try:
        main()
    except (AssertionError, ValueError, KeyError, OSError, json.JSONDecodeError) as error:
        print(f"ASS/SSA host check failed: {error}", file=sys.stderr)
        sys.exit(1)
