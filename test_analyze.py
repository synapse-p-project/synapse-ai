import unittest

from analyze import AnalysisError, check_candidates, parse_conversation, recover_explicit_date, recover_explicit_time
from analyze import resolve_date, resolve_time
from evaluate import match_events


class ValidationTests(unittest.TestCase):
    def test_relative_date_uses_the_message_that_supplied_the_phrase(self):
        messages = parse_conversation({"schemaVersion": 1, "messages": [
            {"id": "a", "sender": "A", "isSelf": False, "sentDate": "2026-12-31", "text": "내일 7시로 해요"},
            {"id": "b", "sender": "나", "isSelf": True, "sentDate": "2027-01-01", "text": "좋아요"},
        ]})
        result, warnings = check_candidates({"candidates": [{
            "title": "모임", "status": "AGREED", "userRelated": "YES", "evidenceIds": ["a", "b"],
            "date": {"messageId": "a", "text": "내일"}, "time": {"messageId": "a", "text": "7시"},
            "location": {"messageId": "b", "text": "도서관"},
        }]}, messages)
        self.assertEqual(result[0]["date"], "2027-01-01")
        self.assertIsNone(result[0]["time"])
        self.assertIsNone(result[0]["location"])
        self.assertNotIn("location", result[0]["fieldEvidence"])
        self.assertEqual(len(warnings), 2)

    def test_no_schedule_and_invalid_response_are_distinct(self):
        self.assertEqual(check_candidates({"candidates": []}, {}), ([], []))
        with self.assertRaises(AnalysisError):
            check_candidates({"candidates": [{
                "title": "회의", "status": "AGREED", "userRelated": "YES", "evidenceIds": ["unknown"],
            }]}, {})

    def test_time_recovery_requires_unambiguous_evidence(self):
        messages = {"a": {"text": "내일 오후 2시에 회의할까요?"},
                    "b": {"text": "좋아요"}, "c": {"text": "혹시 4시는 어때요?"}}
        self.assertEqual(recover_explicit_time(["a", "b"], messages),
                         ("14:00", {"messageId": "a", "text": "오후 2시"}))
        self.assertIsNone(recover_explicit_time(["a", "c"], messages))
        self.assertIsNone(recover_explicit_time(["a"], {"a": {"text": "오후 2시까지 내주세요"}}))

    def test_date_recovery_checks_for_conflicting_days_and_availability(self):
        messages = {
            "a": {"sentDate": "2026-11-13", "text": "내일 오후 2시에 회의합니다"},
            "b": {"sentDate": "2026-11-13", "text": "오후 4시로 변경 확정입니다"},
            "c": {"sentDate": "2026-11-13", "text": "모레도 괜찮습니다"},
            "d": {"sentDate": "2026-11-13", "text": "22일부터 가능합니다"},
        }
        self.assertEqual(recover_explicit_date(["a", "b"], messages),
                         ("2026-11-14", {"messageId": "a", "text": "내일"}))
        self.assertIsNone(recover_explicit_date(["a", "c"], messages))
        self.assertIsNone(recover_explicit_date(["d"], messages))

    def test_calendar_and_clock_boundaries(self):
        self.assertEqual(resolve_date("다음 주 월요일", "2026-11-13"), "2026-11-16")
        self.assertEqual(resolve_date("2026년 11월 14일", None), "2026-11-14")
        self.assertIsNone(resolve_date("내일", None))
        self.assertIsNone(resolve_date("11월 12일", "2026-11-13"))
        self.assertEqual(resolve_date("22일이요", "2026-11-17"), "2026-11-22")
        self.assertIsNone(resolve_date("22일", "2026-11-25"))
        self.assertIsNone(resolve_date("31일", "2026-11-25"))
        self.assertEqual(resolve_time("오후 2시 반"), "14:30")
        self.assertEqual(resolve_time("오전 12시"), "00:00")
        self.assertIsNone(resolve_time("25시"))

    def test_matching_keeps_each_event_separate_and_counts_extra_candidates(self):
        expected = [{"anchorId": "a"}, {"anchorId": "b"}]
        candidates = [{"evidenceIds": ["a", "b"]}, {"evidenceIds": ["a"]}, {"evidenceIds": ["a"]}]
        owners, duplicates = match_events(expected, candidates)
        self.assertEqual(len(owners), 2)
        self.assertEqual(owners[0], 1)
        self.assertEqual(duplicates, 1)
