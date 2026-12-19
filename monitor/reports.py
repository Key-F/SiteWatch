"""Missed scheduled checks and an offline Excel export of the monitoring journal."""

from datetime import datetime, timedelta, timezone
from io import BytesIO
import re
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

import xlsxwriter


GRACE_MS = 30 * 60 * 1000
_OFFSET = re.compile(
    r"(?:UTC|GMT|UT)?([+-])([0-9]{1,2})(?:(:?)([0-9]{2})(?:\3([0-9]{2}))?)?"
)


def android_zone(key):
    """Resolve IANA region IDs and fixed-offset IDs accepted by java.time.ZoneId."""
    if not isinstance(key, str) or not key or key.startswith("right/"):
        raise ValueError("Invalid zone ID")
    if key in ("UTC", "UT", "GMT", "Z"):
        return timezone(timedelta(0), key)
    match = _OFFSET.fullmatch(key)
    if not match:
        return ZoneInfo(key)
    sign, hours, _, minutes, seconds = match.groups()
    h, m, s = int(hours), int(minutes or 0), int(seconds or 0)
    if (minutes and len(hours) != 2) or m > 59 or s > 59 or h > 18 or (h == 18 and (m or s)):
        raise ValueError("Invalid fixed UTC offset")
    delta = timedelta(hours=h, minutes=m, seconds=s)
    return timezone(-delta if sign == "-" else delta, key)


def warning(config, results, now_ms):
    """Return at most one warning. Both inputs must belong to the same SIM."""
    if not config or not config["enabled"] or not config["sites"]:
        return None
    cutoff = now_ms - GRACE_MS
    if cutoff <= config["received"]:
        return None
    try:
        zone = android_zone(config["zone"])
    except (ValueError, ZoneInfoNotFoundError):
        # A guessed local time could incorrectly flag an absent check.
        return None

    today = datetime.fromtimestamp(cutoff // 1000, zone).date()
    latest = None
    # Include the previous occurrence of today's weekday. Compare instants,
    # since a gap may shift 02:50 beyond 03:10. fold=0 uses the earlier offset
    # in an overlap and the pre-transition offset in a gap, as in Plan.next.
    for offset in range(8):
        day = today - timedelta(days=offset)
        for minute in config["days"][day.weekday()]:
            hour, minute = divmod(minute, 60)
            local = datetime(day.year, day.month, day.day, hour, minute, tzinfo=zone, fold=0)
            instant = int(local.timestamp()) * 1000
            if config["received"] < instant <= cutoff and (latest is None or instant > latest):
                latest = instant
    if latest is None:
        return None

    # A recorded network failure or SIM skip also accounts for the site.
    # A manual run has planned=0 and can never cover a scheduled occurrence.
    covered = {row["site"] for row in results if row["planned"] == latest}
    missing = [url for url in config["sites"] if url not in covered]
    if missing:
        return {"planned": latest, "missing": missing, "zone": config["zone"]}
    return None


_COLUMNS = [
    ("Начало проверки", 30), ("Сайт", 40), ("Результат", 23),
    ("Оператор", 19), ("Местоположение", 24), ("Метка SIM", 20),
    ("Код HTTP", 14), ("Длительность, мс", 22), ("Запуск", 19),
    ("По плану", 30), ("Часовой пояс", 24), ("Сеть", 24),
    ("Подробности проверки", 46), ("Снимок", 13), ("Примечание к снимку", 48),
    ("Получено сервером", 30), ("ID записи", 40),
]


def excel(rows):
    """Export the given order, with native dates/numbers and inert text cells."""
    output = BytesIO()
    with xlsxwriter.Workbook(output, {
        "in_memory": True, "strings_to_urls": False, "strings_to_formulas": False,
    }) as book:
        sheet = book.add_worksheet("Проверки")
        sheet.hide_gridlines(2)
        sheet.freeze_panes(1, 2)
        sheet.set_tab_color("#14766C")
        sheet.set_landscape()
        sheet.repeat_rows(0)
        sheet.set_row(0, 32)
        header = book.add_format({
            "bold": True, "font_color": "#FFFFFF", "bg_color": "#103E40",
            "valign": "vcenter", "indent": 1,
        })
        for column, (name, width) in enumerate(_COLUMNS):
            sheet.set_column(column, column, width)
            sheet.write_string(0, column, name, header)

        styles = {}

        def style(background, **options):
            key = (background, tuple(options.items()))
            if key not in styles:
                styles[key] = book.add_format({
                    "bg_color": background, "font_color": "#153E40", "valign": "vcenter",
                    "bottom": 1, "bottom_color": "#E1EDEB", **options,
                })
            return styles[key]

        last = 0
        for last, row in enumerate(rows, 1):
            bg = "#FFFFFF" if last % 2 else "#F2F8F7"
            text = style(bg, text_wrap=True)
            center = style(bg, align="center")
            try:
                zone = android_zone(row["zone"])
            except (ValueError, ZoneInfoNotFoundError):
                zone = timezone.utc
            for col, field in ((0, "started"), (9, "planned"), (15, "received")):
                if field == "planned" and not row[field]:
                    continue
                stamp = datetime.fromtimestamp(row[field] / 1000, zone)
                # Excel stores a naive serial value. Keep the actual UTC offset
                # in the format, including on days with two equal wall times.
                offset = stamp.strftime("%z")
                visible = offset[:3] + ":" + offset[3:5]
                if len(offset) > 5:
                    visible += ":" + offset[5:7]
                fmt = 'dd.mm.yyyy hh:mm:ss "{}"'.format(visible)
                sheet.write_datetime(last, col, stamp.replace(tzinfo=None),
                                     style(bg, num_format=fmt, align="center"))
            skipped = row["route"] == "skipped"
            if skipped:
                status, fill, ink = "Пропущено", "#FFF1D6", "#855004"
            elif row["ok"]:
                status, fill, ink = "Доступен", "#DDF5EB", "#075D49"
            else:
                status = "Ошибка HTTP" if row["code"] >= 400 else "Не подтверждено"
                fill, ink = "#FFE8E5", "#9E3029"
            sheet.write_string(last, 2, status, style(fill, font_color=ink, bold=True, align="center"))
            if not skipped:
                if row["code"]:
                    sheet.write_number(last, 6, row["code"], center)
                sheet.write_number(last, 7, row["duration"], style(bg, num_format="#,##0"))
            sheet.write_string(last, 8, "По расписанию" if row["planned"] else "Вручную", center)
            sheet.write_string(last, 10, str(zone), text)
            sheet.write_string(last, 11, "Нет мобильной сети" if skipped else "Мобильная сеть", text)
            sheet.write_string(last, 13, "Да" if row["shot"] else "Нет", center)
            for col, key in ((1, "site"), (3, "operator"), (4, "location"), (5, "label"),
                             (12, "detail"), (14, "note"), (16, "id")):
                sheet.write_string(last, col, row[key] or "", text)
        sheet.autofilter(0, 0, last, len(_COLUMNS) - 1)
    return output.getvalue()
