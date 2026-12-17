"""Exercise a disposable EQAO environment, creating mock attempts and records.

Required environment variables:
EQAO_TEST_URL points to the environment's student portal.
EQAO_TEST_ACCOUNTS points to an untracked JSON file with username/password entries
in order: teacher, their student, another teacher, their student.
"""
import concurrent.futures
import csv
import io
import json
import os
from pathlib import Path
import time
from urllib.error import HTTPError
from urllib.request import Request, urlopen

BASE = os.environ["EQAO_TEST_URL"].rstrip("/")
PASSWORDS = json.loads(Path(os.environ["EQAO_TEST_ACCOUNTS"]).read_text(encoding="utf-8"))
if len(PASSWORDS) != 4:
    raise ValueError("Provide exactly four synthetic accounts.")
TEACHER, STUDENT, OTHER_TEACHER, OTHER_STUDENT = PASSWORDS
EQAO = "/api/eqao"

def request(path, method="GET", data=None, token=None, status=200):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    payload = json.dumps(data).encode() if data is not None else None
    try:
        reply = urlopen(Request(BASE + path, payload, headers, method=method), timeout=20)
    except HTTPError as failure:
        reply = failure
    with reply:
        body = reply.read()
        assert reply.code == status, (method, path, reply.code, body[:450])
        return json.loads(body) if reply.headers.get_content_type() == "application/json" else body.decode()

def login(name):
    return request("/api/auth/login", "POST", {"username": name, "password": PASSWORDS[name]})["accessToken"]

def get(path, token, **kwargs):
    return request(EQAO + path, token=token, **kwargs)

def post(path, token, data=None, **kwargs):
    return request(EQAO + path, "POST", data, token, **kwargs)

def answer(attempt, item, value, token, **kwargs):
    return post(f"/attempts/{attempt}/questions/{item}/submit", token, {"answer": value}, **kwargs)

def start(assignment, token):
    return post(f"/assignments/{assignment}/start", token, {})["id"]

def finish(attempt, stage, token):
    return post(f"/attempts/{attempt}/finish-stage/{stage}", token, {})

def create(label, **settings):
    return post("/assignments", teacher, {"title": label, "students": [student_id], **settings})["id"]

assert "<app-root" in request("/global-ielts-eqao")
request(EQAO, status=401)
teacher, student, other_teacher, other_student = map(login, (TEACHER, STUDENT, OTHER_TEACHER, OTHER_STUDENT))
roster = get("", teacher)["students"]
assert len(roster) == 1, roster
student_id = roster[0]["id"]
other_id = get("", other_teacher)["students"][0]["id"]
post("/assignments", teacher, {"title": "Forbidden", "students": [other_id]}, status=404)
get("/bank", student, status=403)
bank = get("/bank", teacher)
key = {q["id"]: q for q in bank}
assert [sum(q["stage"] == index for q in bank) for index in (1, 2, 3, 4)] == [14, 13, 14, 13]
assert [q["id"] for q in bank if q["experimental"]] == ["A14", "A27", "B14", "B27"]
assert [sum(q["expectation"].startswith(strand) and not q["experimental"] for q in bank) for strand in "BCDEF"] == [10, 18, 8, 8, 6]
assert len(key) == 54
print("PASS: route, auth, class isolation and fixed blueprint")

practice = create("Regression practice " + str(int(time.time())))
attempt = start(practice, student)
assert start(practice, student) == attempt
view = get(f"/attempts/{attempt}", student)
assert view["mode"] == "PRACTICE" and len(view["items"]) == 14
assert not ({"correctAnswer", "explanation", "experimental", "expectation"} & view["items"][0].keys())
get(f"/attempts/{attempt}", other_student, status=404)
get(f"/teacher/attempts/{attempt}", other_teacher, status=404)
get(f"/teacher/attempts/{attempt}", student, status=403)
answer(attempt, "B01", key["B01"]["correctAnswer"], student, status=409)
question = f"/attempts/{attempt}/questions/A04"
request(EQAO + question + "/draft", "PUT", {"answer": "30/2", "flagged": True, "revision": 0}, student)
request(EQAO + question + "/draft", "PUT", {"answer": "15", "flagged": True, "revision": 0}, student, 409)
student = login(STUDENT)
reopened = next(q for q in get(f"/attempts/{attempt}", student)["items"] if q["id"] == "A04")
assert reopened["answer"] == "30/2" and reopened["flagged"]
assert answer(attempt, "A04", "30/2", student)["correct"] is True
assert request(EQAO + question + "/submitted-flag", "PUT", {"flagged": False}, student)["flagged"] is False
request(EQAO + question + "/draft", "PUT", {"answer": "7", "flagged": False, "revision": 1}, student, 409)
assert answer(attempt, "A05", key["A05"]["correctAnswer"], student)["correct"]
assert answer(attempt, "A01", list(reversed(key["A01"]["correctAnswer"])), student)["correct"]

def race(pick):
    try:
        answer(attempt, "A02", pick, student)
        return 200
    except AssertionError as failure:
        assert failure.args[0][2] == 409, failure
        return 409
with concurrent.futures.ThreadPoolExecutor(max_workers=2) as workers:
    assert sorted(workers.map(race, ["option-1", "option-2"])) == [200, 409]
assert answer(attempt, "A03", "option-1", student)["correct"] is False
assert answer(attempt, "A03", "option-1", student)["correct"] is False
answer(attempt, "A03", "option-2", student, status=409)
report = get(f"/teacher/attempts/{attempt}", teacher)
by_id = {row["question_id"]: row for row in report}
assert by_id["A03"]["original_answer"] == "option-1" and by_id["A03"]["correct_answer"] == "option-2"
assert by_id["A03"]["question_version"] and by_id["A03"]["submitted_at"]
assert by_id["A03"]["student_id"] == student_id and by_id["A03"]["attempt_id"] == attempt and by_id["A03"]["exam_id"]
assert by_id["A03"]["possible_misconception"] and by_id["A06"]["status"] == "Unanswered"
dash = get(f"/assignments/{practice}/dashboard", teacher)
assert dash["optionCounts"]["A03"] == {"option-1": 1} and dash["expectationStats"]["D1"] == [1, 0]
export = get(f"/assignments/{practice}/export?attempt={attempt}&incorrectOnly=true", teacher)
rows = list(csv.DictReader(io.StringIO(export)))
assert rows and all(row["status"] == "Incorrect" for row in rows)
assert "A03" in {row["question_id"] for row in rows}
get(f"/assignments/{practice}/export", other_teacher, status=404)
target = post(f"/teacher/attempts/{attempt}/practice", teacher, {})["id"]
assert target != attempt
target_view = get(f"/attempts/{target}", student)
assert target_view["specialized"] and "A03" in {q["id"] for q in target_view["items"]}
answer(target, "A03", "option-2", student)
assert finish(target, 1, student)["finished"]
assert get(f"/teacher/attempts/{attempt}", teacher)[2]["status"] == "Incorrect"
state = finish(attempt, 1, student)
assert len(state["items"]) == 27 and state["items"][14]["id"] == "A15"
prior = state["items"][2]
assert prior["id"] == "A03" and prior["locked"] and prior["answer"] == "option-1" and not prior["correct"]
assert state["items"][5]["locked"] and not state["items"][5]["submitted"] and state["items"][5]["answer"] is None
answer(attempt, "A06", key["A06"]["correctAnswer"], student, status=409)
assert answer(attempt, "A16", key["A16"]["correctAnswer"], student)["correct"]
answer(attempt, "A03", "option-1", student, status=409)
post(f"/attempts/{attempt}/questions/A03/view", student, {}, status=409)
pending = finish(attempt, 2, student)
assert pending["sessionBPending"] and pending["items"] == []
assert get(f"/attempts/{attempt}", login(STUDENT))["sessionBPending"]
answer(attempt, "B01", key["B01"]["correctAnswer"], student, status=409)
post(f"/attempts/{attempt}/finish-stage/3", student, {}, status=409)
resumed = post(f"/attempts/{attempt}/start-session-b", student, {})
assert not resumed["sessionBPending"] and len(resumed["items"]) == 41 and resumed["items"][27]["id"] == "B01"
assert post(f"/attempts/{attempt}/start-session-b", student, {})["stageStartedAt"] == resumed["stageStartedAt"]
assert answer(attempt, "B01", key["B01"]["correctAnswer"], student)["correct"]
print("PASS: closed stages are read-only and future questions remain hidden, Session B starts separately, and the timer does not reset on retry")
print("PASS: original answers, autosave, relogin, rounding alternatives, retry, concurrent locking, dashboard, reports and new practice attempt")

official = create("Regression official", mode="OFFICIAL_SIMULATION", maxAttempts=3)
for scenario in ("all", "blank", "experimental"):
    attempt = start(official, student)
    for stage in range(1, 5):
        if stage == 3:
            assert post(f"/attempts/{attempt}/start-session-b", student, {})["stage"] == 3
        for item in (q for q in bank if q["stage"] == stage):
            if scenario == "all" or (scenario == "experimental" and item["experimental"]):
                receipt = answer(attempt, item["id"], item["correctAnswer"], student)
                assert receipt == {"locked": True}, receipt
        state = finish(attempt, stage, student)
        if stage < 4:
            assert "score" not in state and not state["finished"]
            assert all("correct" not in q for q in state["items"])
    assert state["finished"]
    assert state["score"]["possible"] == 50
    assert state["score"]["correct"] == (50 if scenario == "all" else 0)
    assert "experimentalAnswered" not in state["score"]
    assert state["items"] == []
post(f"/assignments/{official}/start", student, {}, status=409)
print("PASS: official result embargo, 50/50 all correct, 0/50 blank and 0/50 experimental-only, attempt limits")
