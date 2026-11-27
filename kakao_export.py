"""Read and analyze a KakaoTalk TXT export on the local PC."""

import json
import re
from dataclasses import dataclass
from datetime import date, datetime, time
from pathlib import Path
from time import perf_counter

from analyze import AnalysisError, infer
from schedule_review import review_candidates

DATE_LINE = re.compile(r"^-+\s*(\d{4})년\s*(\d{1,2})월\s*(\d{1,2})일[^-]*-+\s*$")
PC_MESSAGE = re.compile(r"^\[(.*?)\]\s*\[(?:(오전|오후)\s+)?(\d{1,2}):(\d{2})\]\s?(.*)$")
MOBILE_MESSAGE = re.compile(
    r"^(\d{4})년\s*(\d{1,2})월\s*(\d{1,2})일\s*(?:(오전|오후)\s+)?"
    r"(\d{1,2}):(\d{2}),\s*(.*?)\s+:\s?(.*)$"
)
WINDOW_MESSAGES = 20
OVERLAP = 6
WINDOW_BYTES = 4400
MESSAGE_BYTES = 2200


@dataclass
class ChatMessage:
    line: int
    sent_date: date | None
    sent_time: time
    sender: str
    text: str

    @property
    def id(self):
        return f"L{self.line}"

    def model_input(self, self_sender):
        body = self.text.strip()
        encoded = body.encode("utf-8")
        if len(encoded) > MESSAGE_BYTES:
            half = MESSAGE_BYTES // 2
            body = (encoded[:half].decode("utf-8", "ignore") + "\n[중간 생략]\n"
                    + encoded[-half:].decode("utf-8", "ignore"))
        return {
            "id": self.id, "sender": self.sender, "isSelf": self.sender == self_sender, "text": body,
            "sentDate": self.sent_date.isoformat() if self.sent_date else None,
        }


def parse_clock(period, hour, minute):
    hour = int(hour)
    if period:
        if not 1 <= hour <= 12:
            raise ValueError("잘못된 시각")
        hour = hour % 12 + (12 if period == "오후" else 0)
    return time(hour, int(minute))


def read_export(path: Path):
    with path.open("rb") as stream:
        bom = stream.read(4)
    encodings = ("utf-16",) if bom.startswith((b"\xff\xfe", b"\xfe\xff")) else ("utf-8-sig", "cp949")
    for encoding in encodings:
        try:
            with path.open("r", encoding=encoding) as stream:
                messages = parse_export(stream)
        except UnicodeDecodeError:
            continue
        if messages:
            return messages
    raise ValueError("메시지를 읽을 수 없습니다. 한국어 카카오톡 대화 내보내기 TXT를 선택해 주세요.")


def parse_export(lines):
    messages = []
    day = None
    current = None
    body = []

    def finish():
        if current:
            current.text = "\n".join(body).strip()
            messages.append(current)

    for line_no, raw in enumerate(lines, 1):
        line = raw.rstrip("\r\n")
        heading = DATE_LINE.fullmatch(line)
        pc = PC_MESSAGE.fullmatch(line)
        mobile = MOBILE_MESSAGE.fullmatch(line)
        try:
            if heading:
                next_day = date(*map(int, heading.groups()))
                finish()
                day, current, body = next_day, None, []
                continue
            if pc:
                sender, period, hour, minute, text = pc.groups()
                match_day = day
            elif mobile:
                year, month, dom, period, hour, minute, sender, text = mobile.groups()
                match_day = date(int(year), int(month), int(dom))
            else:
                if current:
                    body.append(line)
                continue
            stamp = parse_clock(period, hour, minute)
        except ValueError:
            if current:
                body.append(line)
            continue
        finish()
        day = match_day
        current = ChatMessage(line_no, day, stamp, sender.strip() or "발신자 미확인", "")
        body = [text]
    finish()
    return messages


def select_messages(messages, start, end, limit, offset=0):
    """Pick up to limit messages from the end of an inclusive date range."""
    if start and end and start > end:
        raise ValueError("시작일이 종료일보다 늦습니다.")
    if limit < 1 or offset < 0:
        raise ValueError("메시지 수는 1 이상, 건너뛸 수는 0 이상이어야 합니다.")
    eligible = [
        item for item in messages
        if (not start or item.sent_date and item.sent_date >= start)
        and (not end or item.sent_date and item.sent_date <= end)
    ]
    selected_end = max(0, len(eligible) - offset)
    return eligible[max(0, selected_end - limit):selected_end], len(eligible)


def make_windows(messages, self_sender):
    entries = [message.model_input(self_sender) for message in messages]
    truncated = sum(len(message.text.strip().encode("utf-8")) > MESSAGE_BYTES for message in messages)
    sizes = [len(json.dumps(entry, ensure_ascii=False).encode("utf-8")) + 2 for entry in entries]
    windows = []
    start = 0
    while start < len(entries):
        end, size = start, 0
        while end < min(start + WINDOW_MESSAGES, len(entries)):
            if end > start and size + sizes[end] > WINDOW_BYTES:
                break
            size += sizes[end]
            end += 1
        windows.append(entries[start:end])
        if end == len(entries):
            break
        overlap = min(OVERLAP, (end - start) // 3)
        start = end - overlap
    return windows, truncated


def merge_candidate(existing, candidate, window):
    """Collapse overlapping results only when evidence and event details agree."""
    normalized_title = lambda value: re.sub(r"[^\w]", "", value.casefold())
    for old in existing:
        if window in old["windows"] or not set(old["evidenceIds"]) & set(candidate["evidenceIds"]):
            continue
        common = [field for field in ("date", "time", "location") if old[field] and candidate[field]]
        if any(old[field] != candidate[field] for field in common):
            continue
        same_title = normalized_title(old["title"]) == normalized_title(candidate["title"])
        shared_fields = {span["messageId"] for span in old["fieldEvidence"].values()} & {
            span["messageId"] for span in candidate["fieldEvidence"].values()
        }
        same_evidence = set(old["evidenceIds"]) == set(candidate["evidenceIds"])
        if not (same_title and (common or same_evidence or shared_fields) or len(common) == 3):
            continue
        contradictions = (old["userRelated"], candidate["userRelated"])
        if set(contradictions) == {"YES", "NO"}:
            continue
        for field in ("date", "time", "location"):
            if not old[field] and candidate[field]:
                old[field] = candidate[field]
                old["fieldEvidence"][field] = candidate["fieldEvidence"][field]
        if old["userRelated"] == "UNKNOWN":
            old["userRelated"] = candidate["userRelated"]
        if old["status"] == "UNCLEAR" or candidate["status"] == "AGREED":
            old["status"] = candidate["status"]
        old["evidenceIds"] = sorted(set(old["evidenceIds"]) | set(candidate["evidenceIds"]),
                                    key=lambda message_id: int(message_id[1:]))
        old["windows"].append(window)
        return True
    existing.append({**candidate, "windows": [window], "review": "미검토"})
    return False


def analyze_export(messages, self_sender, progress, should_stop, port=18081):
    windows, truncated = make_windows(messages, self_sender)
    result = {
        "schemaVersion": 1, "runAt": datetime.now().astimezone().isoformat(timespec="seconds"),
        "selectedMessages": len(messages), "totalWindows": len(windows), "completedWindows": 0,
        "successfulWindows": 0, "truncatedMessages": truncated, "mergedCandidates": 0,
        "candidates": [], "windowResults": [],
    }
    started = perf_counter()
    for index, window in enumerate(windows, 1):
        if should_stop():
            break
        progress(index, len(windows))
        entry = {"index": index, "firstId": window[0]["id"], "lastId": window[-1]["id"],
                 "messageCount": len(window)}
        try:
            response = infer({"schemaVersion": 1, "messages": window}, port, 120)
        except AnalysisError as error:
            entry["error"] = str(error)
        else:
            result["successfulWindows"] += 1
            entry.update(warnings=response["warnings"], candidateCount=len(response["candidates"]))
            for candidate in response["candidates"]:
                result["mergedCandidates"] += merge_candidate(result["candidates"], candidate, index)
        result["windowResults"].append(entry)
        result["completedWindows"] += 1
    result["stopped"] = result["completedWindows"] < result["totalWindows"]
    # Include only source messages from completed windows in cross-window review.
    if result["completedWindows"]:
        last_id = result["windowResults"][-1]["lastId"]
        covered = [message for message in messages if message.line <= int(last_id[1:])]
    else:
        covered = []
    result["candidates"], result["excludedCandidates"], result["linkedUpdates"] = review_candidates(
        result["candidates"], covered
    )
    result["elapsedSeconds"] = round(perf_counter() - started, 2)
    return result
