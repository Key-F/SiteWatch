"""Flask integration tests. Each test owns a fresh local database and a fake clock."""

import base64
import sqlite3
import tempfile
import unittest
import uuid
from contextlib import closing
from datetime import datetime
from io import BytesIO
from pathlib import Path
from unittest.mock import patch
from xml.etree import ElementTree as ET
from zipfile import ZipFile

import service


MINUTE = 60_000
TUESDAY = int(datetime.fromisoformat("2026-12-15T10:00:00+03:00").timestamp()) * 1000
URLS = ["https://example.org/", "https://example.org/login"]
IDENTITY = {"operator": "Оператор", "location": "Москва", "label": "SIM 1"}
CONFIG = dict(enabled=True, shots=True, revision=1, zone="Europe/Moscow",
              days=[[], [600], [], [], [600], [], []], sites=URLS)
JPEG = ("/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAP//////////////////////////////////////////////////////////////////////////////////////"
        "2wBDAf//////////////////////////////////////////////////////////////////////////////////////"
        "wAARCAABAAEDASIAAhEBAxEB/8QAFQABAQAAAAAAAAAAAAAAAAAAAAX/xAAUEAEAAAAAAAAAAAAAAAAAAAAA/"
        "8QAFAEBAAAAAAAAAAAAAAAAAAAAAP/EABQRAQAAAAAAAAAAAAAAAAAAAAD/2gAMAwEAAhEDEQA/AJwAB//Z")


def result(**values):
    return dict(dict(id=str(uuid.uuid4()), started=TUESDAY, planned=TUESDAY, site=URLS[0],
                     route="mobile", code=200, ok=True, detail="HTTP 200", duration=105,
                     note="", zone="Europe/Moscow"), **values)


class MonitorTest(unittest.TestCase):
    def setUp(self):
        self.stamp = TUESDAY - MINUTE
        clock = patch.object(service, "now", side_effect=lambda: self.stamp)
        clock.start()
        self.addCleanup(clock.stop)
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.database = Path(directory.name) / "monitor.db"
        self.key = str(uuid.uuid4())
        self.app = service.create_app(directory.name, service.digest(self.key))
        self.app.testing = True
        self.admin = self.app.test_client()
        self.phone = self.app.test_client()
        self.cookie = self.post("login", {"key": self.key}).headers["Set-Cookie"]

    def call(self, method, path, status, phone=False, token=None, client=None, **kw):
        if client is None:
            client = self.phone if phone or token else self.admin
        headers = kw.pop("headers", {})
        if token:
            headers["Authorization"] = "Bearer " + token
        response = client.open(service.PREFIX + "/api/" + path, base_url=service.HOST,
                               method=method, headers=headers, **kw)
        self.assertEqual(response.status_code, status, path)
        self.assertIn("no-store", response.headers["Cache-Control"])
        return response

    def post(self, path, data, status=200, **kw):
        return self.call("POST", path, status, json=data, **kw)

    def get(self, path, status=200, **kw):
        return self.call("GET", path, status, **kw)

    def board(self, client=None):
        return self.get("board?date=2026-12-15", client=client).get_json()

    def pair(self, identity=None):
        invite = self.post("invite", identity or IDENTITY).get_json()
        paired = self.post("pair", {"code": invite["code"]}, phone=True).get_json()
        return invite["sim"], paired["token"]

    def team_code(self, rotate=False):
        link = self.post("team", {"rotate": True} if rotate else {}).get_json()["link"]
        prefix = "https://felgon.ru/monitor/#team="
        self.assertTrue(link.startswith(prefix))
        code = link[len(prefix):]
        self.assertTrue(code)
        return code

    def work_link_login(self, code):
        client = self.app.test_client()
        self.post("login", {"team": code}, client=client)
        self.assertEqual(self.board(client)["role"], "team")
        return client

    def password_login(self, credentials):
        client = self.app.test_client()
        self.post("login", credentials, client=client)
        expected = {"owner": "owner", "work": "team"}[credentials["username"]]
        self.assertEqual(self.board(client)["role"], expected)
        return client

    def test_password_initialization_and_login_validation(self):
        anonymous = self.app.test_client()
        owner = dict(username="owner", password=uuid.uuid4().hex[:12])
        work = dict(username="work", password=uuid.uuid4().hex)
        self.post("password", owner, 401, client=anonymous)
        self.post("password", dict(owner, password=owner["password"][:11]), 400)
        for credentials in (owner, work):
            self.post("password", dict(credentials, initialize=True))
            different = dict(credentials, password=uuid.uuid4().hex, initialize=True)
            self.post("password", different, 409)
            self.password_login(credentials)
        self.post("login", dict(owner, password=work["password"]), 401, client=anonymous)
        self.post("login", dict(work, username="unknown"), 401, client=anonymous)
        self.post("login", dict(work, key=self.key), 400, client=anonymous)
        self.get("board?date=2026-12-15", 401, client=anonymous)

    def test_password_storage_limits_and_login_throttling(self):
        work = dict(username="work", password=uuid.uuid4().hex * 4)
        self.post("password", dict(work, password=work["password"] + "x"), 400)
        self.post("password", dict(work, password=" " * 12), 400)
        self.post("password", work)
        with closing(sqlite3.connect(self.database)) as db:
            encoded = db.execute("SELECT password_hash FROM accounts WHERE username='work'").fetchone()[0]
            self.assertNotIn(work["password"], encoded)
        self.password_login(work)
        client = self.app.test_client()
        # A separate address exhausts its own login budget without affecting
        # the pairing endpoint or another browser on a different network.
        headers = {"X-Real-IP": "192.0.2.1"}
        for _ in range(25):
            self.post("login", {"team": "invalid"}, 401, client=client, headers=headers)
        self.post("login", work, 429, client=client, headers=headers)
        self.post("pair", {"code": "invalid"}, 401, client=client, headers=headers)
        self.password_login(work)

    def test_password_roles_enforce_management_rights(self):
        owner = dict(username="owner", password=uuid.uuid4().hex)
        work = dict(username="work", password=uuid.uuid4().hex)
        self.post("password", owner)
        manager = self.password_login(owner)
        self.post("password", work, client=manager)
        worker = self.password_login(work)
        link = self.team_code()
        sim, token = self.pair()
        for member in (worker, self.work_link_login(link)):
            self.post("revoke", {"sim": sim}, 403, client=member)
            self.post("team", {}, 403, client=member)
            self.post("team", {"rotate": True}, 403, client=member)
            for username in ("work", "owner"):
                self.post("password", dict(username=username, password=uuid.uuid4().hex),
                          403, client=member)
        self.post("result", result(), token=token)
        self.assertEqual(self.board(worker)["results"], self.board(manager)["results"])
        self.assertTrue(self.post("team", {}, client=manager).get_json()["link"].endswith(link))
        self.post("revoke", {"sim": sim}, client=manager)
        self.post("result", result(), 401, token=token)

    def test_work_password_change_ends_work_sessions_and_preserves_links(self):
        code = self.team_code()
        old = dict(username="work", password=uuid.uuid4().hex)
        self.post("password", old)
        workers = [self.password_login(old), self.password_login(old), self.work_link_login(code)]
        new = dict(old, password=uuid.uuid4().hex)
        self.post("password", new)
        for client in workers:
            self.get("board?date=2026-12-15", 401, client=client)
        self.post("login", old, 401, client=self.app.test_client())
        self.password_login(new)
        self.assertEqual(self.board()["role"], "owner")
        self.assertEqual(self.team_code(), code)
        self.work_link_login(code)

    def test_owner_password_change_keeps_current_owner_and_personal_link(self):
        old = dict(username="owner", password=uuid.uuid4().hex)
        self.post("password", old)
        current = self.password_login(old)
        other = self.password_login(old)
        worker = self.work_link_login(self.team_code())
        new = dict(old, password=uuid.uuid4().hex)
        self.post("password", new, client=current)
        self.assertEqual(self.board(current)["role"], "owner")
        self.assertEqual(self.board(worker)["role"], "team")
        for client in (self.admin, other):
            self.get("board?date=2026-12-15", 401, client=client)
        self.post("login", old, 401, client=self.app.test_client())
        self.password_login(new)
        self.post("login", {"key": self.key})
        self.assertEqual(self.board()["role"], "owner")

    def test_password_logins_survive_restart(self):
        code = self.team_code()
        owner = dict(username="owner", password=uuid.uuid4().hex)
        work = dict(username="work", password=uuid.uuid4().hex)
        self.post("password", owner)
        self.post("password", work)
        self.app = service.create_app(str(self.database.parent), service.digest(self.key))
        self.app.testing = True
        self.password_login(owner)
        self.password_login(work)
        self.work_link_login(code)
        personal = self.app.test_client()
        self.post("login", {"key": self.key}, client=personal)
        self.assertEqual(self.board(personal)["role"], "owner")

    def test_owner_and_shared_link_are_distinct_and_survive_restart(self):
        self.assertEqual(self.board()["role"], "owner")
        anonymous = self.app.test_client()
        self.post("team", {}, 401, client=anonymous)
        code = self.team_code()
        self.assertEqual(self.team_code(), code)
        self.post("login", {"key": code}, 401, client=anonymous)
        self.get("board?date=2026-12-15", 401, client=anonymous)
        first = self.work_link_login(code)
        second = self.work_link_login(code)
        self.post("logout", {}, client=first)
        self.get("board?date=2026-12-15", 401, client=first)
        self.assertEqual(self.board(second)["role"], "team")

        # Retain each browser's cookie jar while the WSGI app restarts.
        self.app = service.create_app(str(self.database.parent), service.digest(self.key))
        self.app.testing = True
        self.admin.application = second.application = self.app
        self.assertEqual(self.board()["role"], "owner")
        self.assertEqual(self.board(second)["role"], "team")
        self.assertEqual(self.team_code(), code)
        self.work_link_login(code)

    def test_team_reads_exports_and_invites_but_cannot_manage_access(self):
        member = self.work_link_login(self.team_code())
        self.call("OPTIONS", "invite", 403, client=member)
        invite = self.post("invite", IDENTITY, client=member).get_json()
        sim = invite["sim"]
        self.post("invite", {"sim": sim}, 403, client=member)
        self.post("team", {}, 403, client=member)
        self.post("team", {"rotate": True}, 403, client=member)
        paired = self.post("pair", {"code": invite["code"]}, phone=True).get_json()
        self.post("revoke", {"sim": sim}, 403, client=member)
        self.post("unpair", {}, 401, client=member)
        self.stamp = TUESDAY
        record = result(jpeg=JPEG)
        self.post("result", record, token=paired["token"])
        self.assertEqual(self.board(member)["results"], self.board()["results"])
        shot = self.get(f"shot/{sim}/{record['id']}", client=member)
        self.assertEqual(shot.data, base64.b64decode(JPEG))
        report = self.get("export?date=2026-12-15", client=member)
        with ZipFile(BytesIO(report.data)) as archive:
            sheet = ET.fromstring(archive.read("xl/worksheets/sheet1.xml"))
        self.assertEqual(len(sheet.findall(".//{*}row")), 2)

    def test_rotation_revokes_all_team_sessions_but_keeps_phone_history_and_owner(self):
        code = self.team_code()
        members = [self.work_link_login(code), self.work_link_login(code)]
        sim, token = self.pair()
        self.post("config", CONFIG, token=token)
        self.stamp = TUESDAY
        record = result(jpeg=JPEG)
        self.post("result", record, token=token)
        history = self.board()["results"]
        path = f"shot/{sim}/{record['id']}"
        replacement = self.team_code(rotate=True)
        self.assertNotEqual(replacement, code)
        self.assertEqual(self.team_code(), replacement)
        for member in members:
            self.get("board?date=2026-12-15", 401, client=member)
            self.get("export?date=2026-12-15", 401, client=member)
            self.get(path, 401, client=member)
            self.post("invite", IDENTITY, 401, client=member)
        self.post("login", {"team": code}, 401, client=self.app.test_client())
        board = self.board()
        self.assertEqual(board["role"], "owner")
        self.assertEqual(board["results"], history)
        self.assertEqual(board["sims"][0]["config"]["sites"], URLS)
        member = self.work_link_login(replacement)
        self.assertEqual(self.get(path, client=member).data, base64.b64decode(JPEG))
        self.post("result", result(site=URLS[1]), token=token)
        self.assertEqual(len(self.board(member)["results"]), 2)

    def test_login_rights_logout_and_session_expiry(self):
        for flag in ("Secure", "HttpOnly", "SameSite=Strict", "Path=/monitor/"):
            self.assertIn(flag, self.cookie)
        self.post("login", {"key": "wrong"}, 401, phone=True)
        self.get("board?date=2026-12-15", 401, phone=True)
        self.post("invite", IDENTITY, 401, phone=True)
        self.post("invite", IDENTITY, 403, headers={"Origin": "https://example.org"})
        self.call("POST", "invite", 403, data={"label": "test"})
        sim, token = self.pair()
        self.post("config", CONFIG, 401)
        self.post("result", result(), 401)
        self.get("export?date=2026-12-15", 401, token=token)
        self.get("board?date=2026-12-15", 401, token=token)
        self.post("revoke", {"sim": sim}, 401, token=token)
        self.post("logout", {})
        self.get("board?date=2026-12-15", 401)
        self.post("login", {"key": self.key})
        self.stamp += 30 * service.DAY
        self.get("board?date=2026-12-15", 401)

    def test_invites_expiry_replacement_and_single_use(self):
        first = self.post("invite", IDENTITY).get_json()
        self.assertEqual(first["expires"], self.stamp + 15 * MINUTE)
        self.assertTrue(first["link"].endswith("#pair=" + first["code"]))
        self.assertTrue(first["qr"].startswith("data:image/svg+xml;base64,"))
        self.stamp = first["expires"]
        self.post("pair", {"code": first["code"]}, 401, phone=True)
        sim = {"sim": first["sim"]}
        old = self.post("invite", sim).get_json()
        current = self.post("invite", sim).get_json()
        self.post("pair", {"code": old["code"]}, 401, phone=True)
        code = current["code"].lower()
        data = {"code": code[:4] + "-" + code[4:8] + " " + code[8:]}
        paired = self.post("pair", data, phone=True).get_json()
        self.assertTrue(paired.pop("token"))
        self.assertEqual(paired, IDENTITY)
        self.post("pair", data, 401, phone=True)
        self.post("invite", sim, 409)
        device = self.board()["sims"][0]
        self.assertEqual(device["paired"], self.stamp)
        self.assertNotIn("token", device)
        self.assertNotIn("invite", device)

    def test_config_ignores_old_revisions_and_distinguishes_schedule_changes(self):
        _, token = self.pair()
        received = self.stamp
        days = [[], [1080, 600, 600], [], [], [], [], []]
        payload = dict(CONFIG, days=days, revision=4)
        self.post("config", payload, token=token)
        self.stamp += 2 * MINUTE
        for rev in (3, 4):
            self.post("config", dict(CONFIG, enabled=False, revision=rev), token=token)
        saved = self.board()["sims"][0]["config"]
        self.assertEqual(saved["days"][1], [600, 1080])
        self.assertTrue(saved["enabled"])
        self.assertEqual(saved["revision"], 4)
        self.post("config", dict(payload, revision=5, shots=False), token=token)
        self.assertEqual(self.board()["sims"][0]["config"]["received"], received)
        self.post("config", dict(CONFIG, revision=6), token=token)
        self.assertEqual(self.board()["sims"][0]["config"]["received"], self.stamp)
        self.post("config", dict(CONFIG, revision=7, days=[[1440]] * 7), 400, token=token)
        self.stamp += 45 * MINUTE
        self.assertIsNone(self.board()["sims"][0]["warning"])

    def test_warning_after_30_minutes_and_late_results(self):
        _, token = self.pair()
        self.post("config", CONFIG, token=token)
        self.stamp = TUESDAY + 30 * MINUTE - 1
        self.post("result", result(planned=0), token=token)
        self.assertIsNone(self.board()["sims"][0]["warning"])
        self.stamp += 1
        self.assertEqual(self.board()["sims"][0]["warning"],
                         dict(planned=TUESDAY, zone=CONFIG["zone"], missing=URLS))
        self.post("result", result(route="skipped", code=0, ok=False, detail="Нет SIM"), token=token)
        self.assertEqual(self.board()["sims"][0]["warning"]["missing"], URLS[1:])
        self.post("result", result(site=URLS[1], code=503, ok=False, detail="Ошибка"), token=token)
        self.assertIsNone(self.board()["sims"][0]["warning"])

    def test_ten_independent_phones_with_two_daily_slots(self):
        phones = []
        for i in range(10):
            sim, token = self.pair(dict(IDENTITY, label=f"SIM {i + 1}"))
            self.post("config", dict(CONFIG, days=[[600 + i, 1080 + i]] * 7), token=token)
            phones.append((sim, token))
        for offset in (0, 480):
            for i, (sim, token) in enumerate(phones):
                self.stamp = TUESDAY + (offset + i) * MINUTE
                for url in URLS:
                    if offset == 480 and i == 3 and url == URLS[1]:
                        continue
                    report = result(site=url, started=self.stamp + 100, planned=self.stamp)
                    self.post("result", report, token=token)
        self.stamp = TUESDAY + (480 + 30 + 9) * MINUTE
        board = self.board()
        self.assertEqual(len(board["results"]), 39)
        warnings = {s["id"]: s["warning"]["missing"] for s in board["sims"] if s["warning"]}
        self.assertEqual(warnings, {phones[3][0]: [URLS[1]]})
        due = TUESDAY + (480 + 3) * MINUTE
        self.post("result", result(site=URLS[1], started=due, planned=due), token=phones[3][1])
        board = self.board()
        self.assertFalse(any(s["warning"] for s in board["sims"]))
        self.assertEqual(len(board["results"]), 40)

    def test_idempotent_result_and_private_photo_retention(self):
        sim, token = self.pair()
        other, other_token = self.pair(dict(IDENTITY, label="SIM 2"))
        self.stamp = TUESDAY + service.DAY
        data = result(jpeg=JPEG)
        self.post("result", data, token=token)
        self.post("result", dict(data, duration=888, jpeg=""), token=token)
        self.post("result", dict(data, jpeg=""), token=other_token)
        rows = self.board()["results"]
        self.assertEqual(len(rows), 2)
        saved = next(r for r in rows if r["sim"] == sim)
        self.assertTrue(saved["shot"])
        self.assertNotIn("jpeg", saved)
        self.assertEqual(saved["duration"], 105)
        path = f"shot/{sim}/{data['id']}"
        self.get(path, 401, phone=True)
        self.get(path, 401, token=token)
        self.get(f"shot/{other}/{data['id']}", 404)
        self.stamp = TUESDAY + 90 * service.DAY - 1
        self.post("login", {"key": self.key})
        photo = self.get(path)
        self.assertEqual(photo.mimetype, "image/jpeg")
        self.assertEqual(photo.data, base64.b64decode(JPEG))
        self.stamp += 1
        self.get(path, 404)
        self.app.cleanup()
        self.post("result", data, token=token)
        self.post("result", result(jpeg=JPEG), token=token)
        with closing(sqlite3.connect(self.database)) as db:
            self.assertEqual(db.execute("SELECT COUNT(*) FROM shots").fetchone()[0], 0)
        rows = self.board()["results"]
        self.assertEqual(len(rows), 3)
        self.assertFalse(any(row["shot"] for row in rows))

    def test_validation_daily_board_and_range_export(self):
        _, token = self.pair()
        for data in (result(jpeg="!!"), result(code=500), result(route="skipped", ok=False),
                     result(site="https://example.org:invalid/")):
            self.post("result", data, 400, token=token)
        midnight = TUESDAY - 10 * 60 * MINUTE
        for started in (midnight - 1, midnight, midnight + service.DAY - 1, midnight + service.DAY):
            self.post("result", result(started=started, planned=0), token=token)
        self.assertEqual([r["started"] for r in self.board()["results"]],
                         [midnight + service.DAY - 1, midnight])
        self.get("export?date=invalid", 400)
        self.get("export?date=2026-12-16&end=2026-12-15", 400)
        self.get("board?date=2026-12-15&end=2026-12-16", 400)
        response = self.get("export?date=2026-12-15&end=2026-12-16")
        self.assertIn("spreadsheetml.sheet", response.mimetype)
        self.assertIn("SiteWatch-2026-12-15.xlsx", response.headers["Content-Disposition"])
        with ZipFile(BytesIO(response.data)) as archive:
            sheet = ET.fromstring(archive.read("xl/worksheets/sheet1.xml"))
        self.assertEqual(len(sheet.findall(".//{*}row")), 4)  # header + 3 records

    def test_admin_revocation_and_device_unpair_preserve_history(self):
        sim, token = self.pair()
        _, other_token = self.pair(dict(IDENTITY, label="SIM 2"))
        self.post("config", CONFIG, token=token)
        self.stamp = TUESDAY + 31 * MINUTE
        self.post("result", result(), token=token)
        self.post("revoke", {"sim": sim})
        self.post("result", result(), 401, token=token)
        self.post("config", CONFIG, 401, token=token)
        self.post("invite", {"sim": sim}, 409)
        self.post("result", result(), token=other_token)
        self.post("unpair", {}, token=other_token)
        self.post("result", result(), 401, token=other_token)
        data = self.board()
        self.assertEqual(len(data["results"]), 2)
        for device in data["sims"]:
            self.assertTrue(device["revoked"])
            self.assertIsNone(device["warning"])


if __name__ == "__main__":
    unittest.main()
