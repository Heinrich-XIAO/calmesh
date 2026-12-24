#!/usr/bin/env python3
"""Drives the installed app against Android's real calendar provider on an emulator (needs adb root).

Install app and testaccount first. Creates four calendars standing in for Samsung, school, personal and alt, then edits them as a user would.
WIPES the emulator's calendars. Refuses to run on a physical phone.
"""
import re, subprocess, sys, time

SERIAL = sys.argv[1] if len(sys.argv) > 1 else "emulator-5556"
assert SERIAL.startswith("emulator-"), "emulators only"
C = "content://com.android.calendar"
TYPE = {"alt": "com.calmesh.test"}  # The testaccount app signs "alt" in. upload() plays its sync.
def SA(n): return f"caller_is_syncadapter=true&account_name={n}&account_type={TYPE.get(n, 'LOCAL')}"
HOUR = 3_600_000
T0 = (int(time.time() * 1000) // 86_400_000 + 2) * 86_400_000 + 9 * HOUR

def sh(cmd):
    r = subprocess.run(["adb", "-s", SERIAL, "shell", cmd], capture_output=True, text=True, timeout=60)
    out = r.stdout + r.stderr
    if "Exception" in out or "Error while" in out: raise RuntimeError(f"{cmd}\n{out[:800]}")
    return out

def q(s): return "'" + str(s) + "'"
def bind(d):
    kinds = lambda v: "n:" if v is None else "l:" + str(v) if isinstance(v, int) else "s:" + v
    return " ".join("--bind " + q(k + ":" + kinds(v)) for k, v in d.items())
def insert(uri, **d): sh(f"content insert --uri {q(C + uri)} {bind(d)}")
def update(uri, **d): sh(f"content update --uri {q(C + uri)} {bind(d)}")
def rows(uri, cols, where="1=1"):
    out = sh(f"content query --uri {q(C + uri)} --projection {':'.join(cols)} --where {q(where)}")
    pat = re.compile(r"Row: \d+ " + ", ".join(f"{c}=(.*?)" for c in cols) + r"$", re.M | re.S)
    return [dict(zip(cols, m.groups())) for m in pat.finditer(out)]

NAMES = ["samsung", "school", "personal", "alt"]
def setup():
    sh("am force-stop com.calmesh.app; pm clear com.calmesh.app; pm clear com.android.providers.calendar")
    for perm in ("READ", "WRITE"): sh(f"pm grant com.calmesh.app android.permission.{perm}_CALENDAR")
    sh("am start -W -n com.calmesh.testaccount/.AddAccount")
    for n in NAMES:
        insert("/calendars?" + SA(n), account_name=n, account_type=TYPE.get(n, "LOCAL"), name=n, calendar_displayName=n,
               calendar_access_level=700, ownerAccount=n, visible=1, sync_events=1, calendar_timezone="Europe/London")
    return {r["name"]: int(r["_id"]) for r in rows("/calendars", ["_id", "name"])}

def event(cal, title, start, **kw):
    d = dict(calendar_id=IDS[cal], title=title, dtstart=start, eventTimezone="Europe/London")
    d.update(kw if "duration" in kw else {"dtend": start + HOUR, **kw}); insert("/events", **d)
COLS = ["_id", "title", "dtstart", "dtend", "duration", "rrule", "hasAlarm", "eventStatus", "original_id", "originalInstanceTime"]
def events(cal, extra=""): return rows("/events", COLS, f"calendar_id={IDS[cal]} AND deleted=0{extra}")
def find(cal, title): return next(e for e in events(cal, " AND original_id IS NULL") if e["title"] == title)
def titles(cal): return sorted(e["title"] for e in events(cal, " AND original_id IS NULL"))
def instances(cal):
    a, b = T0 - 86_400_000, T0 + 40 * 86_400_000
    return sorted((r["title"], int(r["begin"]), int(r["end"])) for r in
                  rows(f"/instances/when/{a}/{b}", ["title", "begin", "end"], f"calendar_id={IDS[cal]} AND (eventStatus IS NULL OR eventStatus!=2)"))

def upload():
    for e in rows("/events", ["_id", "_sync_id"], f"calendar_id={IDS['alt']} AND deleted=0"):
        if e["_sync_id"] == "NULL": update(f"/events/{e['_id']}?" + SA("alt"), _sync_id="g" + e["_id"])

def ui():
    sh("uiautomator dump /sdcard/u.xml >/dev/null 2>&1"); return sh("cat /sdcard/u.xml")
def tap(label):
    for _ in range(12):
        m = re.search(r'<node[^>]*text="' + re.escape(label) + r'"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', ui(), re.I)
        if m:
            x1, y1, x2, y2 = map(int, m.groups()); sh(f"input tap {(x1 + x2) // 2} {(y1 + y2) // 2}"); return
        time.sleep(1)
        if _ in (3, 7): sh("input swipe 200 500 200 200 200")
    raise AssertionError(f"no button {label!r} on screen")
def wait(what, ok, limit=45):
    end = time.time() + limit
    while time.time() < end:
        if ok(): print("PASS", what, flush=True); return
        time.sleep(0.7)
    print("FAIL", what); [print(c, *instances(c), sep="\n  ") for c in NAMES]; sys.exit(1)

IDS = setup()
event("samsung", "Gym", T0)
event("personal", "Dentist", T0 + 3 * HOUR, description="Bring card")
event("personal", "Holiday", (T0 // 86_400_000 + 5) * 86_400_000, dtend=(T0 // 86_400_000 + 7) * 86_400_000, allDay=1, eventTimezone="UTC")
event("school", "Maths", T0 + 5 * HOUR, duration="P3600S", rrule="FREQ=DAILY;COUNT=10")
maths = find("school", "Maths")["_id"]
D = 86_400_000
update(f"/events/{maths}?" + SA("school"), _sync_id="school-maths")  # as an uploaded series would have
insert(f"/exception/{maths}", originalInstanceTime=T0 + 5 * HOUR + D, eventStatus=2)
insert(f"/exception/{maths}", originalInstanceTime=T0 + 5 * HOUR + 2 * D, title="Test", dtstart=T0 + 6 * HOUR + 2 * D, duration="P7200S", eventStatus=1)

sh("input keyevent 224; wm dismiss-keyguard; am start -n com.calmesh.app/.MainActivity")
ALL = ["Dentist", "Gym", "Holiday", "Maths"]
tap("Preview and start"); tap("Start")
wait("first sync copies everything everywhere", lambda: all(titles(c) == ALL for c in NAMES))
others = [n for n in NAMES if n != "alt"]
wait("phone-only calendars have the cancelled and changed occurrences at once",
     lambda: len(instances("school")) == 12 and all(instances(c) == instances("school") for c in others))
assert len(instances("alt")) == 13; print("PASS the account copy shows the plain series until it uploads")
upload()
wait("every occurrence matches, including the cancelled and changed ones",
     lambda: len(instances("school")) == 12 and all(instances(c) == instances("school") for c in NAMES))
assert all(e["hasAlarm"] in ("0", "NULL") for c in NAMES for e in events(c)); print("PASS copies have no reminders")

sh("input keyevent 3")  # Home: everything below must happen in the background.
update(f"/events/{find('alt', 'Gym')['_id']}", title="Gym with Sam", dtstart=T0 + HOUR, dtend=T0 + 2 * HOUR)
wait("background: editing a copy reaches the original and the rest", lambda: all("Gym with Sam" in titles(c) for c in NAMES), 45)
m = find("alt", "Maths")["_id"]
insert(f"/exception/{m}", originalInstanceTime=T0 + 5 * HOUR + 4 * D, eventStatus=2)
wait("background: cancelling one occurrence of a copy reaches the original",
     lambda: len(instances("school")) == 11 and all(instances(c) == instances("school") for c in NAMES), 45)
update(f"/events/{find('school', 'Maths')['_id']}", dtstart=T0 + 7 * HOUR)
wait("background: moving a series with changed occurrences", lambda: upload() or all(instances(c) == instances("school") for c in NAMES), 45)
event("samsung", "New thing", T0 + 9 * HOUR)
wait("background: a new event is copied", lambda: all("New thing" in titles(c) for c in NAMES), 45)

upload(); time.sleep(8)
snap = lambda: {c: events(c) for c in NAMES}
before = snap(); time.sleep(12); assert before == snap(); print("PASS settles with no further writes")
assert all(len(titles(c)) == 5 for c in NAMES); print("PASS no duplicates")

sh("am start -n com.calmesh.app/.MainActivity"); tap("Remove all copies"); tap("Remove")
wait("remove all copies leaves only originals", lambda: titles("samsung") == ["Gym with Sam", "New thing"] and
     titles("school") == ["Maths"] and titles("personal") == ["Dentist", "Holiday"] and titles("alt") == [])
print("ALL PASS")
