import unittest
from datetime import date, time

from kakao_export import ChatMessage, make_windows, merge_candidate, parse_export, select_messages
from schedule_review import review_candidates


class ExportTests(unittest.TestCase):
    def test_pc_headers_mobile_timestamps_and_multiline_body(self):
        messages = parse_export([
            "저장한 날짜 : 2026-11-17\n",
            "--------------- 2026년 11월 17일 화요일 ---------------\n",
            "[A] [오전 12:10] 내일 7시 어때요?\n",
            "장소는 도서관이요.\n",
            "2026년 11월 18일 오후 12:01, B : 좋아요\n",
        ])
        self.assertEqual([(m.id, m.sent_date, m.sent_time) for m in messages], [
            ("L3", date(2026, 11, 17), time(0, 10)),
            ("L5", date(2026, 11, 18), time(12, 1)),
        ])
        self.assertEqual(messages[0].text, "내일 7시 어때요?\n장소는 도서관이요.")
        self.assertTrue(messages[1].model_input("B")["isSelf"])

    def test_recent_slice_and_overlap_preserve_source_ids(self):
        messages = parse_export(["--- 2026년 11월 17일 ---\n", *[
            f"[A] [오전 10:00] 예시 {n}\n" for n in range(50)
        ]])
        selected, total = select_messages(messages, None, date(2026, 11, 17), 32, 4)
        windows, truncated = make_windows(selected, "A")
        self.assertEqual((total, len(selected), truncated), (50, 32, 0))
        self.assertEqual([item["id"] for item in windows[0][-6:]], [item["id"] for item in windows[1][:6]])
        self.assertEqual({item["id"] for span in windows for item in span}, {item.id for item in selected})

    def test_conflicting_times_are_not_merged(self):
        candidates = []
        event = {"title": "회의", "date": "2026-11-18", "time": "14:00", "location": None,
                 "status": "AGREED", "userRelated": "YES", "evidenceIds": ["L3"], "fieldEvidence": {}}
        self.assertFalse(merge_candidate(candidates, event, 1))
        self.assertTrue(merge_candidate(candidates, {**event, "evidenceIds": ["L3", "L4"]}, 2))
        self.assertFalse(merge_candidate(candidates, {**event, "time": "16:00"}, 3))
        self.assertEqual(len(candidates), 2)
        self.assertEqual(candidates[0]["evidenceIds"], ["L3", "L4"])

    def test_same_candidate_with_missing_fields_merges_on_identical_evidence(self):
        candidates = []
        event = {"title": "회의 제안", "date": None, "time": None, "location": None,
                 "status": "PROPOSED", "userRelated": "UNKNOWN", "evidenceIds": ["L3"], "fieldEvidence": {}}
        merge_candidate(candidates, event, 1)
        self.assertTrue(merge_candidate(candidates, event, 2))
        self.assertEqual(candidates[0]["windows"], [1, 2])

    def test_mail_availability_is_excluded_even_with_a_date(self):
        message = ChatMessage(1, date(2026, 11, 14), time(10), "A",
                              "첫 면담 일정 문의\n25일부터 가능합니다. 편하신 날짜를 알려 주세요.")
        candidate = {"title": "첫 면담 일정", "date": "2026-11-25", "time": None, "location": None,
                     "status": "AGREED", "evidenceIds": [message.id],
                     "fieldEvidence": {"date": {"messageId": message.id, "text": "25일"}}}
        self.assertEqual(review_candidates([candidate], [message]), ([], 1, 0))

    def test_relative_change_links_only_to_a_unique_agreed_meeting(self):
        target_date = date(2026, 11, 20)
        messages = [
            ChatMessage(10, date(2026, 11, 18), time(18), "A", "20일에 회의합니다"),
            ChatMessage(30, target_date, time(16, 32), "A", "회의 시간을 15분만 늦춰도 될까요?"),
            ChatMessage(31, target_date, time(16, 33), "B", "네 괜찮습니다"),
        ]
        candidate = {"title": "팀 회의", "date": "2026-11-20", "time": None, "location": None,
                     "status": "AGREED", "evidenceIds": ["L10"], "fieldEvidence": {}}
        result, _, changes = review_candidates([dict(candidate)], messages)
        self.assertEqual(changes, 1)
        self.assertIsNone(result[0]["time"])
        self.assertEqual(result[0]["timeChanges"][0]["minutes"], 15)
        self.assertEqual(result[0]["evidenceIds"], ["L10", "L30", "L31"])
        result, _, changes = review_candidates([{**candidate, "time": "17:00"}], messages)
        self.assertEqual(changes, 1)
        self.assertEqual(result[0]["time"], "17:15")
        _, _, changes = review_candidates([dict(candidate), {**candidate, "title": "다른 회의"}], messages)
        self.assertEqual(changes, 0)
        messages[2].text = "안 괜찮습니다"
        _, _, changes = review_candidates([dict(candidate)], messages)
        self.assertEqual(changes, 0)
