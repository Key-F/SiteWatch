import unittest
from datetime import datetime, timedelta
from io import BytesIO
from xml.etree import ElementTree as ET
from zipfile import ZipFile
from zoneinfo import ZoneInfoNotFoundError

if __package__:
    from .reports import android_zone, excel, warning
else:
    from reports import android_zone, excel, warning


def ms(iso):
    return int(datetime.fromisoformat(iso).timestamp()) * 1000


URLS = ["https://example.org/", "https://example.org/path?a=1&b=2"]
TUESDAY = ms("2026-12-15T10:00:00+03:00")
HALF_HOUR = 1_800_000


def plan(**overrides):
    config = dict(enabled=True, zone="Europe/Moscow", days=[[], [600, 1080], [], [], [], [], []],
                  sites=URLS, shots=True, revision=1, received=TUESDAY - 60_000)
    return {**config, **overrides}


def result(**overrides):
    data = dict(id="r1", site=URLS[0], planned=TUESDAY, started=TUESDAY + 1500,
                zone="Europe/Moscow", ok=True, code=200, duration=153, route="mobile",
                detail="HTTP 200", note="Есть снимок", shot=True, received=TUESDAY + 8000,
                label="SIM-1", operator="Оператор", location="Москва")
    return {**data, **overrides}


class AndroidZoneTest(unittest.TestCase):
    def test_java_offsets_and_regions(self):
        for key, seconds in (("GMT+03:00", 10800), ("Z", 0), ("UT", 0), ("UTC", 0),
                             ("UT-05:30", -19800), ("+0545", 20700), ("UTC+9", 32400),
                             ("-04:00:15", -14415), ("-18:00", -64800), ("GMT+18", 64800),
                             ("Europe/Moscow", 10800), ("Etc/GMT+5", -18000)):
            with self.subTest(key=key):
                stamp = datetime(2026, 12, 15, tzinfo=android_zone(key))
                self.assertEqual(stamp.utcoffset(), timedelta(seconds=seconds))

    def test_invalid_zone_ids(self):
        for key in ("GMT+18:01", "-19:00", "+24", "UTC-03:60", "UT-4:00", "+04:35:61",
                    "GMT+03:0010", "Region/Unknown", "", None):
            with self.subTest(key=key), self.assertRaises((ValueError, ZoneInfoNotFoundError)):
                android_zone(key)


class WarningTest(unittest.TestCase):
    def test_compact_board_rows_and_android_fixed_offset(self):
        config = plan(zone="GMT+03:00")
        now = TUESDAY + HALF_HOUR
        rows = [dict(site=URLS[0], planned=TUESDAY), dict(site=URLS[1], planned=0)]
        self.assertEqual(warning(config, rows, now),
                         dict(planned=TUESDAY, missing=URLS[1:], zone="GMT+03:00"))
        rows.append(dict(site=URLS[1], planned=TUESDAY))
        self.assertIsNone(warning(config, rows, now))

    def test_exact_threshold_and_config_boundary(self):
        now = TUESDAY + HALF_HOUR
        self.assertIsNone(warning(plan(), [], now - 1))
        self.assertEqual(warning(plan(), [], now),
                         dict(planned=TUESDAY, missing=URLS, zone="Europe/Moscow"))
        for config in (None, plan(enabled=False), plan(sites=[]), plan(days=[[]] * 7),
                       plan(received=TUESDAY), plan(received=TUESDAY + 1)):
            self.assertIsNone(warning(config, [], now))

    def test_late_network_error_and_skip_cover_matching_site_only(self):
        now = TUESDAY + HALF_HOUR
        results = [result(planned=0), result(site=URLS[1], planned=TUESDAY - 604800000),
                   result(site=URLS[1], ok=False, code=0, route="skipped")]
        self.assertEqual(warning(plan(), results, now)["missing"], URLS[:1])
        results.append(result(ok=False, code=503, received=now + 1))
        self.assertIsNone(warning(plan(), results, now + 1))

    def test_only_latest_due_slot_even_if_earlier_missing(self):
        evening = TUESDAY + 8 * 3_600_000
        self.assertEqual(warning(plan(), [], evening + HALF_HOUR - 1)["planned"], TUESDAY)
        now = evening + HALF_HOUR
        self.assertEqual(warning(plan(), [], now)["planned"], evening)
        self.assertIsNone(warning(plan(), [result(site=s, planned=evening) for s in URLS], now))
        before_next_week = TUESDAY + 604800000 - 1
        self.assertEqual(warning(plan(), [], before_next_week)["planned"], evening)

    def test_dst_gap_compares_instants_and_overlap_uses_first_occurrence(self):
        config = plan(zone="Europe/Berlin", received=0, days=[[]] * 6 + [[170, 190]])
        after_gap = ms("2026-03-29T04:20:00+02:00")
        self.assertEqual(warning(config, [], after_gap)["planned"], ms("2026-03-29T03:50:00+02:00"))
        after_fold = ms("2026-10-25T02:55:00+01:00")
        self.assertEqual(warning(config, [], after_fold)["planned"], ms("2026-10-25T02:50:00+02:00"))

    def test_local_midnight_with_non_integral_offset(self):
        config = plan(zone="Asia/Kathmandu", received=0, days=[[1439]] + [[]] * 6)
        check = ms("2026-12-14T23:59:00+05:45")
        self.assertEqual(warning(config, [], check + HALF_HOUR)["planned"], check)


class ExcelTest(unittest.TestCase):
    def parse(self, rows):
        book = excel(rows)
        self.assertIsInstance(book, bytes)
        with ZipFile(BytesIO(book)) as archive:
            self.assertIsNone(archive.testzip())
            self.assertFalse(any("externalLink" in name for name in archive.namelist()))
            sheet = ET.fromstring(archive.read("xl/worksheets/sheet1.xml"))
            strings = ET.fromstring(archive.read("xl/sharedStrings.xml"))
            self.styles = ET.fromstring(archive.read("xl/styles.xml"))
        self.assertIsNone(sheet.find(".//{*}f"))
        self.assertIsNone(sheet.find(".//{*}hyperlink"))
        self.assertEqual(sheet.find(".//{*}autoFilter").get("ref"), "A1:Q" + str(len(rows) + 1))
        self.assertEqual(sheet.find(".//{*}pane").get("state"), "frozen")
        cells = {}
        for cell in sheet.iterfind(".//{*}c"):
            value = cell.findtext("{*}v")
            cells[cell.get("r")] = ("".join(strings[int(value)].itertext())
                                    if cell.get("t") == "s" else float(value))
        return cells

    def test_empty_export(self):
        self.assertEqual(self.parse([])["A1"], "Начало проверки")

    def test_chronology_status_native_dates_and_numbers(self):
        cells = self.parse([
            result(id="b", planned=0, started=TUESDAY - 3600000, route="skipped", ok=False, code=0),
            result(id="c", started=TUESDAY + 3600000, ok=False, code=503),
            result(id="a", started=TUESDAY),
            result(id="d", ok=False, code=0),
        ])
        self.assertEqual([cells["Q" + str(i)] for i in range(2, 6)], ["b", "c", "a", "d"])
        self.assertEqual([cells["C" + str(i)] for i in range(2, 6)],
                         ["Пропущено", "Ошибка HTTP", "Доступен", "Не подтверждено"])
        self.assertEqual(cells["I2"], "Вручную")
        for cell in ("G2", "H2", "J2", "G5"):
            self.assertNotIn(cell, cells)
        self.assertEqual(cells["G3"], 503)
        self.assertEqual(cells["H3"], 153)
        self.assertAlmostEqual(cells["A4"], 46371 + 10 / 24)
        self.assertEqual(cells["A4"], cells["J4"])
        self.assertEqual(cells["K4"], "Europe/Moscow")

    def test_offset_changes_on_dst_transition(self):
        early = ms("2026-10-25T02:10:00+02:00")
        late = ms("2026-10-25T02:10:00+01:00")
        cells = self.parse([result(zone="Europe/Berlin", planned=early, started=late, received=late)])
        self.assertEqual(cells["A2"], cells["J2"])
        formats = [node.get("formatCode") for node in self.styles.iterfind(".//{*}numFmt")]
        self.assertTrue(any("+01:00" in fmt for fmt in formats))
        self.assertTrue(any("+02:00" in fmt for fmt in formats))

    def test_fixed_offset_export(self):
        cells = self.parse([result(zone="GMT+05:30", started=TUESDAY)])
        self.assertEqual(cells["K2"], "GMT+05:30")
        self.assertAlmostEqual(cells["A2"], 46371 + 12.5 / 24)

    def test_untrusted_fields_stay_plain_text(self):
        row = result(site=URLS[1], operator="=1+1", location="+999", label="@SUM(A1)",
                     detail='=HYPERLINK("https://example.org")', note="-50", id="{=1+2}")
        cells = self.parse([row])
        for column, key in zip("BDEFMOQ", ("site", "operator", "location", "label", "detail", "note", "id")):
            self.assertEqual(cells[column + "2"], row[key])


if __name__ == "__main__":
    unittest.main()
