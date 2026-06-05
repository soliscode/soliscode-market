#!/usr/bin/env python3
"""One-time migration of BOARD.md / BOARD-DONE.md tasks to GitLab issues.

Mapping (see plan / CLAUDE.md history):
  - ### T-#### task        -> issue in soliscode/soliscode-market, IID == T number
  - column Planned         -> open  + label workflow::planned
  - column In Progress     -> open  + label workflow::in-progress
  - column Blocked         -> open  + label workflow::blocked + relates_to link
  - BOARD-DONE.md          -> issue created then closed (no workflow label)
  - feature: F-###         -> group label feature::F-###
  - component: C-XXX       -> group label component:C-XXX
  - tags                   -> kept verbatim in metadata block; tags used >= TAG_LABEL_MIN
                              times across the corpus also become plain group labels
  - inline T-#### refs     -> rewritten to #N (skipped inside fenced code blocks and
                              when followed by '-', i.e. branch names)

Idempotent: existing issues (by IID) and labels are skipped on re-run.

Usage:  GITLAB_TOKEN=... python3 migrate.py [--dry-run]
"""

import json
import os
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

API = "https://gitlab.com/api/v4"
PROJECT_ID = 82409862          # soliscode/soliscode-market
GROUP_ID = 112788819           # soliscode
REPO_ROOT = os.path.normpath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", ".."))
TAG_LABEL_MIN = 4
# structural / cross-reference tags that should not become labels (the full tag list
# is preserved verbatim in each issue's metadata block regardless)
TAG_DENY_RE = re.compile(r"(^|-)t-\d{4}|^post-|^phase-|^follow-up$|^feature-\d+|^split-from", re.I)

WORKFLOW_LABELS = {
    "In Progress": "workflow::in-progress",
    "Planned": "workflow::planned",
    "Blocked": "workflow::blocked",
}
LABEL_COLORS = {
    "workflow::planned": "#1F75CB",
    "workflow::in-progress": "#F0AD4E",
    "workflow::blocked": "#DC3545",
}
FEATURE_COLOR = "#6E49CB"
COMPONENT_COLOR = "#009966"
TAG_COLOR = "#95A5A6"

FRONT_KEYS = ("id", "feature", "component", "tags", "blocked-by", "created", "updated")
TASK_RE = re.compile(r"^### (T-\d{4}) (.+)$")
REF_RE = re.compile(r"T-(\d{4})(?![-\d])")


def api(method, path, params=None, retries=3):
    token = os.environ["GITLAB_TOKEN"]
    url = f"{API}{path}"
    data = None
    if method == "GET" and params:
        url += "?" + urllib.parse.urlencode(params)
    elif params is not None:
        data = json.dumps(params).encode()
    req = urllib.request.Request(url, data=data, method=method)
    req.add_header("PRIVATE-TOKEN", token)
    if data:
        req.add_header("Content-Type", "application/json")
    for attempt in range(retries):
        try:
            with urllib.request.urlopen(req) as resp:
                return json.loads(resp.read() or "null")
        except urllib.error.HTTPError as e:
            body = e.read().decode(errors="replace")[:300]
            if e.code == 429 or e.code >= 500:
                time.sleep(2 * (attempt + 1))
                continue
            raise RuntimeError(f"{method} {path} -> {e.code}: {body}") from e
    raise RuntimeError(f"{method} {path} -> retries exhausted")


def parse_board(path, default_column):
    """Yield dicts: {num, tid, title, front (ordered list of (k,v)), body, column}."""
    with open(path, encoding="utf-8") as f:
        lines = f.read().split("\n")
    tasks, column, i = [], default_column, 0
    while i < len(lines):
        line = lines[i]
        if line.startswith("## "):
            column = line[3:].strip()
            i += 1
            continue
        m = TASK_RE.match(line)
        if not m:
            i += 1
            continue
        tid, title = m.group(1), m.group(2).strip()
        i += 1
        front, body_lines = [], []
        in_front = True
        while i < len(lines) and not TASK_RE.match(lines[i]) and not lines[i].startswith("## "):
            cur = lines[i]
            if in_front:
                if cur.strip() == "":
                    i += 1
                    continue
                key = cur.split(":", 1)[0]
                if key in FRONT_KEYS and ":" in cur:
                    front.append((key, cur.split(":", 1)[1].strip()))
                    i += 1
                    continue
                in_front = False
            body_lines.append(cur)
            i += 1
        # strip trailing '---' separator and surrounding blank lines
        while body_lines and body_lines[-1].strip() in ("", "---"):
            body_lines.pop()
        tasks.append({
            "num": int(tid[2:]),
            "tid": tid,
            "title": title,
            "front": front,
            "body": "\n".join(body_lines).strip("\n"),
            "column": column,
        })
    return tasks


def rewrite_refs(text):
    """T-0068 -> #68 outside fenced code blocks; leave branch names (T-0068-foo) alone."""
    out, fenced = [], False
    for line in text.split("\n"):
        if line.lstrip().startswith("```"):
            fenced = not fenced
            out.append(line)
            continue
        out.append(line if fenced else REF_RE.sub(lambda m: f"#{int(m.group(1))}", line))
    return "\n".join(out)


def build_description(task, source_file):
    front = dict(task["front"])
    blocked = re.findall(r"T-(\d{4})", front.get("blocked-by", ""))
    parts = []
    if blocked and task["column"] == "Blocked":
        parts.append("**Blocked by:** " + ", ".join(f"#{int(b)}" for b in blocked) + "\n")
    meta = "\n".join(f"{k}: {v}" for k, v in task["front"])
    parts.append(f"```\n{meta}\nmigrated: 2026-06-05 from {source_file} (## {task['column']})\n```\n")
    parts.append(rewrite_refs(task["body"]))
    return "\n".join(parts)


def build_labels(task, frequent_tags):
    front = dict(task["front"])
    labels = []
    if not task["done"]:
        labels.append(WORKFLOW_LABELS[task["column"]])
    fm = re.search(r"F-(\d{3})", front.get("feature", ""))
    if fm:
        labels.append(f"feature::F-{fm.group(1)}")
    for comp in re.findall(r"C-[A-Z]+", front.get("component", "")):
        labels.append(f"component:{comp}")
    for tag in [t.strip() for t in front.get("tags", "").split(",") if t.strip()]:
        if tag in frequent_tags:
            labels.append(tag)
    return labels


def main():
    dry = "--dry-run" in sys.argv
    active = parse_board(os.path.join(REPO_ROOT, "BOARD.md"), default_column=None)
    done = parse_board(os.path.join(REPO_ROOT, "BOARD-DONE.md"), default_column="Done")
    for t in active:
        t["done"] = False
    for t in done:
        t["done"] = True
        t["column"] = "Done"
    active = [t for t in active if t["column"] in WORKFLOW_LABELS]
    tasks = sorted(active + done, key=lambda t: t["num"])

    nums = [t["num"] for t in tasks]
    assert len(nums) == len(set(nums)), "duplicate task numbers across BOARD files"

    tag_freq = {}
    for t in tasks:
        for tag in [x.strip() for x in dict(t["front"]).get("tags", "").split(",") if x.strip()]:
            tag_freq[tag] = tag_freq.get(tag, 0) + 1
    frequent_tags = {t for t, n in tag_freq.items()
                     if n >= TAG_LABEL_MIN and not TAG_DENY_RE.search(t)}

    for t in tasks:
        t["labels"] = build_labels(t, frequent_tags)
        t["description"] = build_description(t, "BOARD-DONE.md" if t["done"] else "BOARD.md")

    wanted_labels = {}
    for name in WORKFLOW_LABELS.values():
        wanted_labels[name] = LABEL_COLORS[name]
    for t in tasks:
        for lb in t["labels"]:
            if lb.startswith("feature::"):
                wanted_labels.setdefault(lb, FEATURE_COLOR)
            elif lb.startswith("component:"):
                wanted_labels.setdefault(lb, COMPONENT_COLOR)
            elif lb not in wanted_labels:
                wanted_labels.setdefault(lb, TAG_COLOR)

    print(f"parsed: {len(active)} active + {len(done)} done = {len(tasks)} tasks "
          f"(T-{min(nums):04d}..T-{max(nums):04d})")
    by_col = {}
    for t in tasks:
        by_col[t["column"]] = by_col.get(t["column"], 0) + 1
    print(f"columns: {by_col}")
    print(f"labels to ensure: {len(wanted_labels)} "
          f"({sum(1 for l in wanted_labels if l.startswith('feature::'))} feature, "
          f"{sum(1 for l in wanted_labels if l.startswith('component:'))} component, "
          f"{len(frequent_tags)} tag)")
    print(f"tag labels (freq>={TAG_LABEL_MIN}): {sorted(frequent_tags)}")

    if dry:
        sample = next(t for t in tasks if t["column"] == "Blocked")
        print(f"\n--- sample blocked issue #{sample['num']}: {sample['title']}")
        print(f"labels: {sample['labels']}")
        print(sample["description"][:1200])
        return

    # 1. group labels (idempotent)
    existing = set()
    page = 1
    while True:
        batch = api("GET", f"/groups/{GROUP_ID}/labels", {"per_page": 100, "page": page})
        existing.update(l["name"] for l in batch)
        if len(batch) < 100:
            break
        page += 1
    for name, color in sorted(wanted_labels.items()):
        if name in existing:
            continue
        api("POST", f"/groups/{GROUP_ID}/labels", {"name": name, "color": color})
        print(f"label created: {name}")

    # 2. issues (idempotent by IID)
    existing_iids = set()
    page = 1
    while True:
        batch = api("GET", f"/projects/{PROJECT_ID}/issues",
                    {"per_page": 100, "page": page, "scope": "all"})
        existing_iids.update(i["iid"] for i in batch)
        if len(batch) < 100:
            break
        page += 1
    created = 0
    for t in tasks:
        if t["num"] in existing_iids:
            print(f"skip existing #{t['num']}")
            continue
        api("POST", f"/projects/{PROJECT_ID}/issues", {
            "iid": t["num"],
            "title": f"{t['tid']}: {t['title']}",
            "description": t["description"],
            "labels": ",".join(t["labels"]),
        })
        if t["done"]:
            api("PUT", f"/projects/{PROJECT_ID}/issues/{t['num']}", {"state_event": "close"})
        created += 1
        if created % 20 == 0:
            print(f"created {created} issues...")
        time.sleep(0.15)
    print(f"created {created} issues ({len(existing_iids)} pre-existing skipped)")

    # 3. relates_to links for blocked tasks
    for t in tasks:
        if t["column"] != "Blocked":
            continue
        for b in re.findall(r"T-(\d{4})", dict(t["front"]).get("blocked-by", "")):
            try:
                api("POST", f"/projects/{PROJECT_ID}/issues/{t['num']}/links", {
                    "target_project_id": PROJECT_ID,
                    "target_issue_iid": int(b),
                    "link_type": "relates_to",
                })
                print(f"linked #{t['num']} relates_to #{int(b)}")
            except RuntimeError as e:
                if "already" in str(e).lower() or "409" in str(e):
                    print(f"link #{t['num']} -> #{int(b)} already exists")
                else:
                    raise

    # 4. board lists on the default board
    boards = api("GET", f"/projects/{PROJECT_ID}/boards")
    board_id = boards[0]["id"]
    have = {l["label"]["name"] for l in api("GET", f"/projects/{PROJECT_ID}/boards/{board_id}/lists")
            if l.get("label")}
    group_labels = {l["name"]: l["id"] for l in api(
        "GET", f"/groups/{GROUP_ID}/labels", {"per_page": 100, "search": "workflow::"})}
    for name in ["workflow::planned", "workflow::in-progress", "workflow::blocked"]:
        if name in have:
            continue
        api("POST", f"/projects/{PROJECT_ID}/boards/{board_id}/lists",
            {"label_id": group_labels[name]})
        print(f"board list added: {name}")
    print("done")


if __name__ == "__main__":
    main()
