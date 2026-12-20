"""Public listings. No ticket widgets, posters or private endpoints."""

import json
import re
import unicodedata
from datetime import datetime, date, time
from zoneinfo import ZoneInfo
from urllib.parse import urljoin

from bs4 import BeautifulSoup
from defusedxml import ElementTree
from icalendar import Calendar
from .network import canonical

MONTHS = "января февраля марта апреля мая июня июля августа сентября октября ноября декабря".split()
DATE = r"(\d{1,2})\s+(" + "|".join(MONTHS) + r")\s+(20\d\d)"


def clean(text):
    return " ".join(unicodedata.normalize("NFC", str(text)).split())


def norm(text):
    return clean(text).casefold().replace("ё", "е")


def price(text):
    text = norm(text)
    if text in ("бесплатно", "вход свободный", "бесплатный вход"):
        return "free", 0, 0
    m = re.fullmatch(
        r"(от )?(\d[\d ]*)(?:[-–—]\s*(\d[\d ]*))?\s*(?:₽|руб\.?|рублей|р\.)?", text
    )
    if not m:
        return "unknown", None, None
    low = int(m[2].replace(" ", "")) * 100
    high = int(m[3].replace(" ", "")) * 100 if m[3] else None
    if high is not None:
        return "range", low, high
    if m[1]:
        return "from", low, None
    return ("fixed" if low else "free"), low, low


def dates(text):
    return [
        date(int(y), MONTHS.index(m) + 1, int(d))
        for d, m, y in re.findall(DATE, norm(text))
    ]


def value(node, selector):
    tag = node.select_one(selector)
    return clean(tag.get_text(" ", strip=True)) if tag else ""


def href(node, selector):
    tag = node.select_one(selector)
    return tag.get("href") if tag else None


def status(text):
    x = norm(text)
    if re.search(r"отмен[еа]", x) or "cancelled" in x:
        return "cancelled"
    if "перенес" in x or "postponed" in x or "rescheduled" in x:
        return "postponed"
    return "scheduled"


def iso(v, zone):
    if not v:
        return None
    if isinstance(v, str):
        v = date.fromisoformat(v) if len(v) == 10 else datetime.fromisoformat(v)
    if isinstance(v, datetime):
        return v.astimezone(zone) if v.tzinfo else v.replace(tzinfo=zone)
    return v


def structured(data, kind, zone):
    if kind == "ics":
        for obj in Calendar.from_ical(data).walk("VEVENT"):
            if obj.get("rrule"):
                continue
            start = iso(obj.decoded("dtstart"), zone)
            end = iso(obj.decoded("dtend", None), zone)
            if type(end) is date:
                from datetime import timedelta

                end -= timedelta(days=1)
            yield dict(
                title=str(obj["summary"]),
                external=str(obj["uid"]),
                start=start,
                end=end,
                url=str(obj.get("url", "")),
                venue=str(obj.get("location", "")),
                status=status(obj.get("status", "")),
            )
    elif kind == "rss":
        for obj in ElementTree.fromstring(data).findall(".//item"):
            fields = {v.tag.split("}")[-1]: v.text for v in obj}
            if fields.get("startDate"):
                yield dict(
                    title=fields["title"],
                    start=iso(fields["startDate"], zone),
                    url=fields["link"],
                    external=fields.get("guid"),
                    venue=fields.get("location"),
                )
    else:

        def walk(v):
            if isinstance(v, list):
                for item in v:
                    yield from walk(item)
            elif isinstance(v, dict):
                if str(v.get("@type")).endswith("Event") and v.get("startDate"):
                    loc = v.get("location") or {}
                    offer = v.get("offers") or {}
                    if isinstance(offer, list):
                        offer = offer[0]
                    yield dict(
                        title=v["name"],
                        start=iso(v["startDate"], zone),
                        end=iso(v.get("endDate"), zone),
                        url=v.get("url") or "",
                        external=v.get("@id"),
                        venue=loc.get("name") if isinstance(loc, dict) else loc,
                        amount=str(offer.get("price", ""))
                        if offer.get("priceCurrency") == "RUB"
                        else "",
                        ticket=offer.get("url"),
                        status=status(v.get("eventStatus", "")),
                    )
                yield from walk(v.get("@graph"))

        for script in BeautifulSoup(data, "html.parser").select(
            'script[type="application/ld+json"]'
        ):
            yield from walk(json.loads(script.string))


class SourceAdapter:
    def __init__(self, src):
        self.src = src
        self.kind = src["adapter_type"]
        self.zone = ZoneInfo(src["timezone"])

    def parse(self, data):
        if self.kind in ("jsonld", "rss", "ics"):
            return list(structured(data, self.kind, self.zone)), None
        soup = BeautifulSoup(data, "html.parser", from_encoding="utf-8")
        rows = []
        if self.kind == "drama":
            years = {
                int(v["data-month"]): int(v["data-year"])
                for v in soup.select("[data-year][data-month]")
            }
            for x in soup.select(".container-item .item[data-name]"):
                month = MONTHS.index(norm(value(x, ".other-month"))) + 1
                clock = time.fromisoformat(
                    value(x, ".other-time").replace(" ", "").zfill(5)
                )
                d = date(years[month], month, int(value(x, ".day")))
                button = x.select_one("[data-hwm-event-id]")
                hall = x.find_previous("h2")
                rows.append(
                    dict(
                        title=x["data-name"],
                        start=datetime.combine(d, clock, self.zone),
                        external=button["data-hwm-event-id"] if button else None,
                        url=href(x, ".performance-text a"),
                        venue=self.src["name"] + " · " + clean(hall.get_text())
                        if hall
                        else self.src["name"],
                        age=value(x, ".age"),
                        status=status(value(x, ".perenos")),
                    )
                )
        elif self.kind == "omfil":
            for x in soup.select(".afisha__item"):
                dt = value(x, ".afisha__date")
                t = re.search(r"\d{1,2}:\d{2}", dt)
                day = dates(dt)[0]
                title = value(x, "p.afisha__info-title")
                age = value(x, ".afisha__info-title--small")
                url = href(x, ".afisha__item__pseudo-link")
                rows.append(
                    dict(
                        title=title.removesuffix(age).strip(),
                        age=age,
                        start=datetime.combine(
                            day, time.fromisoformat(t[0].zfill(5)), self.zone
                        )
                        if t
                        else day,
                        external=url.strip("/").split("/")[-1],
                        url=url,
                        venue=self.src["name"] + " · " + value(x, ".afisha__header"),
                        ticket=href(x, '.afisha__footer a[href^="/booking/"]'),
                        availability="sold_out"
                        if "билеты проданы" in norm(value(x, ".afisha__footer"))
                        else "unknown",
                        status=status(value(x, ".afisha__info-text")),
                        tags=["concert"],
                    )
                )
        elif self.kind == "ogik":
            for card in soup.select("li.event-card"):
                interval = dates(value(card, ".event-card__duration"))
                if len(interval) != 2 or interval[1] < interval[0]:
                    continue
                rows.append(
                    dict(
                        title=value(card, ".event-card__title"),
                        start=interval[0],
                        end=interval[1],
                        url=href(card, ".event-card__link"),
                        venue=value(card, ".event-card__place"),
                        tags=["show"],
                    )
                )
        elif self.kind == "vrubel":
            for x in soup.select("article.exhibition-card"):
                ds = dates(value(x, ".exhibition-card__date"))
                if len(ds) != 2 or ds[1] < ds[0]:
                    continue
                url = href(x, "h2 a")
                title = value(x, "h2")
                age = re.search(r"\d{1,2}\+", title)
                rows.append(
                    dict(
                        title=title,
                        start=ds[0],
                        end=ds[1],
                        url=url,
                        venue=value(x, ".exhibition-card__museum"),
                        age=age[0] if age else None,
                        ticket=next(
                            (
                                a["href"]
                                for a in x.select("a[href]")
                                if "купить билет" in norm(a.get_text())
                            ),
                            None,
                        ),
                        tags=["show"],
                    )
                )
        else:
            raise ValueError("unknown adapter")
        return rows, href(
            soup, "a[rel~=next], a.next.page-numbers, ul.pagination li.current + li a"
        )

    def collect(self, client, limit):
        url = self.src["feed_url"]
        results = []
        seen = set()
        while url and url not in seen and len(seen) < limit:
            seen.add(url)
            rows, nxt = self.parse(client.get(url, self.src))
            for row in rows:
                for k in ("url", "ticket", "registration"):
                    if row.get(k):
                        row[k] = canonical(row[k], url)
                if not row.get("url"):
                    row["url"] = url
                if not row["url"].startswith("https://"):
                    raise ValueError("unsecured event URL")
                for action in ("ticket", "registration"):
                    if row.get(action) and not row[action].startswith("https://"):
                        row[action] = None
                if not row.get("venue"):
                    row["venue"] = self.src["name"]
                results.append(row)
            url = urljoin(url, nxt) if nxt else None
        if not results:
            raise ValueError("no records")
        return results, bool(url)
