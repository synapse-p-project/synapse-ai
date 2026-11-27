"""Desktop test app for KakaoTalk exports and the local schedule model."""

import http.client
import json
import os
import queue
import subprocess
import threading
import tkinter as tk
from collections import Counter
from datetime import date
from pathlib import Path
from time import monotonic
from tkinter import filedialog, messagebox, ttk

from kakao_export import analyze_export, read_export, select_messages

PORT = 18081
FONT = "맑은 고딕"
STATES = {"AGREED": "합의됨", "PROPOSED": "제안", "UNCLEAR": "미확정"}
RELATED = {"YES": "관련 있음", "NO": "타인 일정", "UNKNOWN": "확인 필요"}
REVIEW = ("미검토", "맞음", "정보 수정 필요", "일정 아님")


class LocalModel:
    def __init__(self):
        self.process = None
        self.lock = threading.Lock()

    @staticmethod
    def ready():
        client = http.client.HTTPConnection("127.0.0.1", PORT, timeout=1)
        try:
            client.request("GET", "/health")
            response = client.getresponse()
            return response.status == 200 and json.load(response).get("status") == "ok"
        except (OSError, ValueError, http.client.HTTPException):
            return False
        finally:
            client.close()

    def ensure(self, stop):
        if self.ready() or stop.is_set():
            return
        folder = Path(os.environ.get("LOCALAPPDATA", Path.home())) / "ScheduleAiPrototype"
        server = folder / "llama-b12631" / "llama-server.exe"
        model = folder / "qwen3-4b-q4.gguf"
        if not server.is_file() or not model.is_file():
            raise ValueError("로컬 모델 파일을 찾을 수 없습니다. README의 설치 경로를 확인해 주세요.")
        with self.lock:
            if stop.is_set():
                return
            if not self.process or self.process.poll() is not None:
                command = [str(server), "-m", str(model), "--host", "127.0.0.1", "--port", str(PORT),
                           "-c", "4096", "-ngl", "99", "-np", "1"]
                self.process = subprocess.Popen(
                    command, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                    creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
                )
        until = monotonic() + 60
        while monotonic() < until and not stop.is_set():
            if self.ready():
                return
            if self.process.poll() is not None:
                break
            stop.wait(0.35)
        if not stop.is_set():
            raise ValueError("로컬 모델을 시작하지 못했습니다. README의 실행 명령으로 상태를 확인해 주세요.")

    def close(self):
        with self.lock:
            if self.process and self.process.poll() is None:
                self.process.terminate()


class TestApp:
    def __init__(self, root):
        self.root = root
        self.model = LocalModel()
        self.events = queue.Queue()
        self.stop = threading.Event()
        self.worker = None
        self.messages = []
        self.by_id = {}
        self.result = None
        self.path = None
        self.file_label = tk.StringVar(value="카카오톡 대화 내보내기 TXT를 선택하세요.")
        self.sender = tk.StringVar()
        self.start_date = tk.StringVar()
        self.end_date = tk.StringVar()
        self.limit = tk.StringVar(value="120")
        self.offset = tk.StringVar(value="0")
        self.progress_text = tk.StringVar(value="분석할 파일을 열어 주세요.")
        self.summary = tk.StringVar(value="분석 결과가 여기에 표시됩니다.")
        self.review = tk.StringVar(value=REVIEW[0])
        self.missing = tk.StringVar(value="미검토")
        self._layout()
        root.protocol("WM_DELETE_WINDOW", self.close)
        root.after(75, self.poll)

    def _layout(self):
        self.root.title("카카오톡 일정 AI 테스트")
        self.root.geometry("1140x810")
        self.root.minsize(900, 650)
        self.root.option_add("*Font", (FONT, 10))
        style = ttk.Style(self.root)
        style.theme_use("clam")
        style.configure("Treeview", rowheight=30, font=(FONT, 10))
        style.configure("Treeview.Heading", font=(FONT, 10, "bold"))
        style.configure("Title.TLabel", font=(FONT, 19, "bold"))
        style.configure("Summary.TLabel", font=(FONT, 11, "bold"), foreground="#15486c")
        body = ttk.Frame(self.root, padding=16)
        body.pack(expand=True, fill="both")
        ttk.Label(body, text="카카오톡 일정 AI 테스트", style="Title.TLabel").pack(anchor="w")
        files = ttk.Frame(body)
        files.pack(fill="x", pady=(10, 5))
        self.open_btn = ttk.Button(files, text="TXT 열기", command=self.open_file)
        self.open_btn.pack(side="left")
        ttk.Label(files, textvariable=self.file_label).pack(side="left", padx=10)

        options = ttk.Frame(body)
        options.pack(fill="x", pady=5)
        ttk.Label(options, text="내 발신자").pack(side="left")
        self.senders = ttk.Combobox(options, state="readonly", textvariable=self.sender, width=20)
        self.senders.pack(side="left", padx=(5, 12))
        self.entries = []
        for label, var, width in (
            ("시작일", self.start_date, 11), ("종료일", self.end_date, 11),
            ("최근 메시지 수", self.limit, 5), ("최신부터 건너뛸 수", self.offset, 5),
        ):
            ttk.Label(options, text=label).pack(side="left")
            entry = ttk.Entry(options, textvariable=var, width=width)
            entry.pack(side="left", padx=(4, 10))
            self.entries.append(entry)
        ttk.Label(body, text="날짜는 YYYY-MM-DD 형식으로 입력합니다. 비워 두면 전체 날짜에서 범위를 고릅니다.").pack(anchor="w")

        actions = ttk.Frame(body)
        actions.pack(fill="x", pady=8)
        self.run_btn = ttk.Button(actions, text="선택 범위 분석", command=self.start, state="disabled")
        self.run_btn.pack(side="left")
        self.stop_btn = ttk.Button(actions, text="중지", command=self.cancel, state="disabled")
        self.stop_btn.pack(side="left", padx=5)
        self.save_btn = ttk.Button(actions, text="결과 JSON 저장", command=self.save, state="disabled")
        self.save_btn.pack(side="left")
        self.bar = ttk.Progressbar(actions, length=155)
        self.bar.pack(side="right")
        ttk.Label(actions, textvariable=self.progress_text).pack(side="left", padx=10)
        ttk.Label(body, textvariable=self.summary, style="Summary.TLabel").pack(anchor="w", pady=(0, 6))

        tabs = ttk.Notebook(body)
        tabs.pack(fill="both", expand=True)
        pane = ttk.Panedwindow(tabs, orient="vertical")
        tabs.add(pane, text="일정 후보")
        candidate_frame = ttk.Frame(pane)
        pane.add(candidate_frame, weight=1)
        self.candidates = self._tree(candidate_frame, [
            ("title", "일정 제목", 250), ("date", "날짜", 105), ("time", "시각", 68),
            ("location", "장소", 135), ("state", "합의 상태", 90), ("related", "내 일정 여부", 105),
            ("review", "검토 결과", 100),
        ])
        self.candidates.bind("<<TreeviewSelect>>", self.show_candidate)

        detail_frame = ttk.Frame(pane, padding=(0, 5, 0, 0))
        pane.add(detail_frame, weight=1)
        review_bar = ttk.Frame(detail_frame)
        review_bar.pack(fill="x", pady=(0, 3))
        ttk.Label(review_bar, text="선택 후보 검토").pack(side="left", padx=(0, 6))
        self.review_box = ttk.Combobox(review_bar, state="disabled", textvariable=self.review,
                                      values=REVIEW, width=16)
        self.review_box.pack(side="left")
        self.review_box.bind("<<ComboboxSelected>>", self.save_review)
        ttk.Label(review_bar, text="이 범위에 누락된 일정").pack(side="left", padx=(20, 6))
        self.missing_box = ttk.Combobox(review_bar, state="disabled", textvariable=self.missing,
                                       values=("미검토", "없음", "있음"), width=9)
        self.missing_box.pack(side="left")
        self.evidence = self._text(detail_frame)

        messages_tab = ttk.Frame(tabs)
        tabs.add(messages_tab, text="분석한 대화")
        transcripts = ttk.Panedwindow(messages_tab, orient="vertical")
        transcripts.pack(expand=True, fill="both")
        preview = ttk.Frame(transcripts)
        transcripts.add(preview, weight=2)
        self.chat = self._tree(preview, [
            ("line", "원본 줄", 62), ("date", "발송 날짜", 108), ("time", "발송 시각", 76),
            ("sender", "발신자", 140), ("text", "메시지", 565),
        ])
        message = ttk.Frame(transcripts)
        transcripts.add(message, weight=1)
        self.full_message = self._text(message)
        self.chat.bind("<<TreeviewSelect>>", self.show_message)
        log_tab = ttk.Frame(tabs)
        tabs.add(log_tab, text="분석 진단")
        self.log = self._text(log_tab)

    @staticmethod
    def _tree(parent, columns):
        keys = [key for key, _, _ in columns]
        tree = ttk.Treeview(parent, columns=keys, show="headings", selectmode="browse", height=9)
        for key, label, width in columns:
            tree.heading(key, text=label)
            tree.column(key, width=width, minwidth=min(width, 55), stretch=key in {"title", "text"})
        scroll = ttk.Scrollbar(parent, orient="vertical", command=tree.yview)
        tree.configure(yscrollcommand=scroll.set)
        scroll.pack(side="right", fill="y")
        tree.pack(fill="both", expand=True)
        return tree

    @staticmethod
    def _text(parent):
        box = tk.Text(parent, wrap="word", height=7, padx=9, pady=7, state="disabled",
                      background="#f4f7fa", font=(FONT, 10))
        scroll = ttk.Scrollbar(parent, orient="vertical", command=box.yview)
        box.configure(yscrollcommand=scroll.set)
        scroll.pack(side="right", fill="y")
        box.pack(fill="both", expand=True)
        return box

    @staticmethod
    def write(box, value):
        box.configure(state="normal")
        box.delete("1.0", "end")
        box.insert("1.0", value)
        box.configure(state="disabled")

    def busy(self, active, stoppable=False):
        available = "disabled" if active else "normal"
        self.open_btn.configure(state=available)
        self.run_btn.configure(state="normal" if not active and self.messages else "disabled")
        self.save_btn.configure(state="normal" if not active and self.result else "disabled")
        self.stop_btn.configure(state="normal" if stoppable else "disabled")
        self.senders.configure(state="disabled" if active else "readonly")
        for entry in self.entries:
            entry.configure(state=available)

    def launch(self, action):
        def work():
            try:
                action()
            except (OSError, ValueError) as error:
                self.events.put(("error", str(error)))
        self.worker = threading.Thread(target=work, daemon=True)
        self.worker.start()

    def open_file(self):
        filename = filedialog.askopenfilename(filetypes=[("카카오톡 대화 TXT", "*.txt")])
        if not filename:
            return
        path = Path(filename)
        self.busy(True)
        self.progress_text.set("대화 파일을 읽는 중입니다.")
        self.launch(lambda: self.events.put(("loaded", (path, read_export(path)))))

    def reset_results(self):
        self.result = None
        for tree in (self.candidates, self.chat):
            tree.delete(*tree.get_children())
        for box in (self.evidence, self.full_message, self.log):
            self.write(box, "")
        for box in (self.review_box, self.missing_box):
            box.configure(state="disabled")
        self.missing.set("미검토")

    def load_messages(self, path, messages):
        self.path, self.messages = path, messages
        self.reset_results()
        counts = Counter(message.sender for message in messages)
        names = [name for name, _ in counts.most_common()]
        self.senders.configure(values=names)
        self.sender.set(names[0] if len(names) == 1 else "")
        self.start_date.set("")
        self.end_date.set("")
        self.offset.set("0")
        dates = [message.sent_date for message in messages if message.sent_date]
        date_range = f"{min(dates)} ~ {max(dates)}" if dates else "날짜 미확인"
        self.file_label.set(f"{path.name}   ·   {len(messages):,}개 메시지   ·   {date_range}")
        self.summary.set("내 발신자를 선택하고 분석할 범위를 지정하세요.")
        self.progress_text.set("파일을 읽었습니다.")
        self.bar.configure(value=0)
        self.busy(False)

    def start(self):
        if not self.sender.get():
            messagebox.showinfo("내 발신자 선택", "대화 파일에서 본인이 사용한 이름을 선택해 주세요.")
            return
        try:
            start = date.fromisoformat(self.start_date.get().strip()) if self.start_date.get().strip() else None
            end = date.fromisoformat(self.end_date.get().strip()) if self.end_date.get().strip() else None
            limit, offset = int(self.limit.get()), int(self.offset.get())
        except ValueError:
            messagebox.showinfo("분석 범위", "날짜는 YYYY-MM-DD, 메시지 수는 정수로 입력해 주세요.")
            return
        try:
            if limit > 2000:
                raise ValueError("한 번에 최대 2,000개까지 분석할 수 있습니다. 날짜나 건너뛸 수로 구간을 나눠 주세요.")
            selected, total = select_messages(self.messages, start, end, limit, offset)
            if not selected:
                raise ValueError("선택 범위에 메시지가 없습니다.")
        except ValueError as error:
            messagebox.showinfo("분석 범위", str(error))
            return

        self.reset_results()
        self.by_id = {message.id: message for message in selected}
        for msg in selected:
            preview = " ".join(msg.text.split())
            self.chat.insert("", "end", iid=msg.id, values=(
                msg.line, msg.sent_date or "—", msg.sent_time.strftime("%H:%M"), msg.sender, preview[:160],
            ))
        self.summary.set(f"분석 범위 {len(selected):,}개 메시지  ·  날짜 조건에 맞는 메시지 {total:,}개")
        self.stop.clear()
        self.busy(True, stoppable=True)
        self.bar.configure(value=0)
        self.progress_text.set("로컬 모델 준비 중입니다.")
        sender = self.sender.get()

        def analyze():
            self.model.ensure(self.stop)
            result = analyze_export(selected, sender, lambda i, n: self.events.put(("progress", (i, n))),
                                    self.stop.is_set, PORT)
            result.update(range={"startDate": start.isoformat() if start else None,
                                 "endDate": end.isoformat() if end else None,
                                 "limit": limit, "offset": offset},
                          fileName=self.path.name)
            self.events.put(("result", result))
        self.launch(analyze)

    def cancel(self):
        self.stop.set()
        self.stop_btn.configure(state="disabled")
        self.progress_text.set("현재 분석 구간이 끝나면 중지합니다.")

    def poll(self):
        try:
            while True:
                kind, payload = self.events.get_nowait()
                if kind == "loaded":
                    self.load_messages(*payload)
                elif kind == "progress" and not self.stop.is_set():
                    current, count = payload
                    self.bar.configure(value=(current - 1) / count * 100)
                    self.progress_text.set(f"분석 구간 {current}/{count}")
                elif kind == "result":
                    self.show_result(payload)
                elif kind == "error":
                    self.busy(False)
                    self.progress_text.set("작업을 완료하지 못했습니다.")
                    messagebox.showerror("작업 오류", payload)
        except queue.Empty:
            pass
        self.root.after(75, self.poll)

    def show_result(self, result):
        self.result = result
        done, total = result["completedWindows"], result["totalWindows"]
        errors = done - result["successfulWindows"]
        for index, candidate in enumerate(result["candidates"]):
            changes = candidate.get("timeChanges", [])
            displayed_time = candidate["time"] or "—"
            if changes and not candidate["time"]:
                displayed_time = "변경 확인"
            self.candidates.insert("", "end", iid=str(index), values=(
                candidate["title"], candidate["date"] or "—", displayed_time,
                candidate["location"] or "—", STATES[candidate["status"]], RELATED[candidate["userRelated"]],
                candidate["review"],
            ))
        messages = [f"긴 메시지의 중간 생략 {result['truncatedMessages']}건",
                    f"후보 검증에서 제외 {result['excludedCandidates']}건",
                    f"앞선 일정과 연결한 시각 변경 {result['linkedUpdates']}건"]
        for entry in result["windowResults"]:
            title = f"구간 {entry['index']} · {entry['firstId']}~{entry['lastId']}"
            if "error" in entry:
                messages.append(f"{title}\n오류 · {entry['error']}")
            else:
                messages.append(f"{title} · 후보 {entry['candidateCount']}건\n"
                                + "\n".join(entry["warnings"]))
        self.write(self.log, "\n\n".join(messages))
        self.summary.set(f"대상 메시지 {result['selectedMessages']:,}개  ·  후보 {len(result['candidates'])}건"
                         f"  ·  겹친 후보 병합 {result['mergedCandidates']}건  ·  {result['elapsedSeconds']:.1f}초")
        state = "중지됨" if result["stopped"] else "완료"
        self.progress_text.set(f"{state} · {done}/{total}구간 · 오류 {errors}구간")
        self.bar.configure(value=done / total * 100)
        self.write(self.evidence, "후보를 선택하면 근거가 표시됩니다." if result["candidates"] else
                   "표시할 후보가 없습니다. 실패한 구간은 분석 진단에서 확인하세요.")
        if result["candidates"]:
            self.candidates.selection_set(self.candidates.get_children()[0])
        self.missing_box.configure(state="readonly")
        self.busy(False)

    def show_candidate(self, _=None):
        selection = self.candidates.selection()
        if not selection or not self.result:
            return
        candidate = self.result["candidates"][int(selection[0])]
        self.review.set(candidate["review"])
        self.review_box.configure(state="readonly")
        lines = [f'{candidate["title"]}  ·  근거 {len(candidate["evidenceIds"])}개']
        fields = {"date": "날짜", "time": "시각", "location": "장소"}
        changes = candidate.get("timeChanges", [])
        for change in changes:
            minutes = change["minutes"]
            direction = "연기" if minutes > 0 else "앞당김"
            lines.append(f'{abs(minutes)}분 {direction}  ·  요청 {change["requestId"]} / 동의 {change["responseId"]}')
        if changes and not candidate["time"]:
            lines.append("기존 시작 시각을 확인할 수 없어 변경 후 시각은 미확정입니다.")
        for field, span in candidate["fieldEvidence"].items():
            original = changes and (field == "time" or
                                    (field == "date" and changes[0]["previousDate"] != candidate["date"]))
            label = ("변경 전 " if original else "") + fields[field]
            lines.append(f'{label} 근거  ·  {span["messageId"]}  {span["text"]}')
        for key in candidate["evidenceIds"]:
            message = self.by_id[key]
            lines.append(f"\n{key}  ·  {message.sent_date or '날짜 미확인'} {message.sent_time:%H:%M}  ·  {message.sender}"
                         f"\n{message.text}")
        self.write(self.evidence, "\n".join(lines))

    def show_message(self, _=None):
        selection = self.chat.selection()
        if selection:
            message = self.by_id[selection[0]]
            self.write(self.full_message, f"{message.sender}  ·  원본 {message.line}번째 줄\n\n{message.text}")

    def save_review(self, _=None):
        selection = self.candidates.selection()
        if selection and self.result:
            self.result["candidates"][int(selection[0])]["review"] = self.review.get()
            self.candidates.set(selection[0], "review", self.review.get())

    def save(self):
        name = filedialog.asksaveasfilename(defaultextension=".json", filetypes=[("결과 JSON", "*.json")],
                                             initialfile="kakao-llm-test.json")
        if not name:
            return
        try:
            clean_candidates = [
                {**{key: value for key, value in item.items() if key != "fieldEvidence"},
                 "fieldEvidence": {key: span["messageId"] for key, span in item["fieldEvidence"].items()}}
                for item in self.result["candidates"]
            ]
            report = {**self.result, "candidates": clean_candidates, "missingReview": self.missing.get()}
            Path(name).write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
            self.progress_text.set("결과 JSON을 저장했습니다.")
        except OSError as error:
            messagebox.showerror("저장 오류", str(error))

    def close(self):
        self.stop.set()
        self.model.close()
        self.root.destroy()


def main():
    root = tk.Tk()
    app = TestApp(root)
    root.mainloop()


if __name__ == "__main__":
    main()
