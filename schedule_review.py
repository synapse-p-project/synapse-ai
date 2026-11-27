"""Reconcile verified candidates against the full selected conversation."""

import re
from datetime import datetime, timedelta


MEETING = re.compile(r"회의|미팅|모임")
EVENT = re.compile(r"회의|미팅|모임|약속|행사|시험|방문|진료|설명회|면담|세미나|멘토링")
TASK_ACTION = re.compile(r"제출|업데이트|검토|발송|전달|확인|업로드|정리|공유")
TASK_OBJECT = re.compile(r"계획서|자료|파일|문서|메일|보고서|피그마|계정")
AVAILABILITY = re.compile(r"참석\s*(?:가능성|가능\s*여부|여부)|(?:가능한|편하신)\s*(?:일정|날짜|시간)|일정\s*문의")
DRAFT_SUBJECT = re.compile(r"첫\s*멘토링\s*일정\s*문의|일정\s*(?:문의|조율|제안)")
FIRM_REPLY = re.compile(r"^(?:네[,\s]*)?(?:괜찮(?:아요|습니다)|상관\s*없(?:어요|습니다)|좋(?:아요|습니다)|그렇게\s*(?:해요|하죠|합시다)|오케이|ㅇㅋ)(?:[.!~ㅋ\s]*)$")
OBJECTION = re.compile(r"안\s*(?:돼|되|될|괜찮)|어렵|힘들|곤란|못\s*(?:해|하|가)|기존\s*시간|^\s*아니요")
RELATIVE_SHIFT = re.compile(
    r"(?P<kind>회의|미팅|모임|약속)(?:(?:의)?\s*(?:시작\s*)?(?:시간|시각)[을를]?)?"
    r"(?:을|를|은|는)?\s*(?P<minutes>\d{1,3})\s*분\s*(?:만|정도)?\s*"
    r"(?P<direction>늦(?:추|춰|출)|미(?:루|뤄|룰)|당(?:기|겨|길))"
)


def is_availability_draft(text):
    return ("\n" in text and DRAFT_SUBJECT.search(text.splitlines()[0])
            and re.search(r"(?:부터|저녁|오전|오후).{0,12}(?:가능|여유롭|참여할 수)", text)
            and re.search(r"편하신|회신|가능하신|맞추겠습니다", text))


def coordination_only(candidate, evidence):
    title = candidate["title"]
    if (TASK_ACTION.search(title) and TASK_OBJECT.search(title) and not EVENT.search(title)
            and not any(re.search(r"만나|모이|회의|미팅", message.text) for message in evidence)):
        return True
    drafts = [message for message in evidence if is_availability_draft(message.text)]
    draft_ids = {message.id for message in drafts}
    draft_fields = {span["messageId"] for span in candidate["fieldEvidence"].values()} & draft_ids
    if drafts and (draft_fields or re.search(r"멘토링|일정\s*문의", title) or len(drafts) == len(evidence)):
        remaining = [message for message in evidence if message.id not in draft_ids]
        if not any(re.search(r"확정(?:했|됐|되었)|예약(?:했|됐|되었)|하기로\s*했|에\s*진행하겠습니다", message.text)
                   for message in remaining):
            return True
    return (not any(candidate[key] for key in ("date", "time", "location"))
            and bool(AVAILABILITY.search(title)))


def superseded_meeting(proposal, candidates, positions, by_id):
    if proposal["status"] != "PROPOSED" or not proposal["date"] or not MEETING.search(proposal["title"]):
        return False
    evidence = "\n".join(by_id[key].text for key in proposal["evidenceIds"])
    if (not re.search(r"온라인|비대면|대면|참석\s*할\s*수|아니면", evidence)
            or re.search(r"별개로|별도\s*회의|따로\s*(?:회의|미팅)|또\s*다른\s*회의", evidence)):
        return False
    end = max(positions[key] for key in proposal["evidenceIds"])
    for event in candidates:
        if (event["status"] != "AGREED" or event["date"] != proposal["date"]
                or not MEETING.search(event["title"])):
            continue
        if proposal["time"] and proposal["time"] != event["time"]:
            continue
        for key in event["evidenceIds"]:
            if 0 < positions[key] - end <= 6 and re.search(r"^\s*(?:그럼|그러면|그렇게)", by_id[key].text):
                return True
    return False


def apply_relative_shifts(candidates, messages, positions):
    count = 0
    for index, request in enumerate(messages):
        shift = RELATIVE_SHIFT.search(request.text)
        if not shift or not request.sent_date:
            continue
        minutes = int(shift["minutes"])
        if not minutes or re.search(
            r"아니|취소|(?:이번|다음)\s*주|내일|모레|\d{1,2}\s*(?:월|일)|[월화수목금토일]요일",
            request.text
        ):
            continue
        if shift["direction"].startswith("당"):
            minutes = -minutes
        # A short affirmative reply in the same conversation turn can confirm the shift.
        requested_at = datetime.combine(request.sent_date, request.sent_time)
        replies = []
        for message in messages[index + 1:index + 5]:
            if message.sent_date != request.sent_date or RELATIVE_SHIFT.search(message.text):
                break
            if datetime.combine(message.sent_date, message.sent_time) - requested_at > timedelta(minutes=30):
                break
            if message.sender != request.sender:
                replies.append(message)
        if any(OBJECTION.search(reply.text) for reply in replies):
            continue
        answer = next((reply for reply in replies if FIRM_REPLY.fullmatch(reply.text.strip())), None)
        if answer is None:
            continue
        kind = MEETING if MEETING.fullmatch(shift["kind"]) else re.compile(r"약속")
        matches = [event for event in candidates if event["status"] == "AGREED"
                   and event["date"] == request.sent_date.isoformat() and kind.search(event["title"])
                   and any(positions[key] < index for key in event["evidenceIds"])]
        if len(matches) != 1:
            continue
        event = matches[0]
        previous_time = event["time"]
        time_basis = event["fieldEvidence"].get("time")
        if previous_time and time_basis and positions[time_basis["messageId"]] >= index:
            continue
        change = {"minutes": minutes, "previousDate": event["date"], "previousTime": previous_time,
                  "requestId": request.id, "responseId": answer.id}
        if previous_time:
            previous = datetime.fromisoformat(f"{event['date']}T{previous_time}")
            current = previous + timedelta(minutes=minutes)
            event["date"] = current.date().isoformat()
            event["time"] = current.strftime("%H:%M")
        event.setdefault("timeChanges", []).append(change)
        event["evidenceIds"] = sorted(set(event["evidenceIds"]) | {request.id, answer.id}, key=positions.get)
        count += 1
    return count


def review_candidates(candidates, messages):
    positions = {message.id: index for index, message in enumerate(messages)}
    by_id = {message.id: message for message in messages}
    retained = [candidate for candidate in candidates
                if not coordination_only(candidate, [by_id[key] for key in candidate["evidenceIds"]])]
    reviewed = [candidate for candidate in retained
                if not superseded_meeting(candidate, retained, positions, by_id)]
    if reviewed:
        updates = apply_relative_shifts(reviewed, messages, positions)
    else:
        updates = 0
    return reviewed, len(candidates) - len(reviewed), updates
