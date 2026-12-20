import json
from datetime import datetime, timezone
from pathlib import Path
import httpx
import pytest
import yaml
from collector.adapters import SourceAdapter, price, norm
from collector.model import Catalog
from collector.network import Fetcher, canonical
from collector.pipeline import collect, export, ROOT

NOW = datetime(2029, 12, 30, tzinfo=timezone.utc)
FIX = (Path(__file__).parent / "fixtures/drama.html").read_bytes()


class Client:
    data = FIX
    fail = False

    def get(self, url, src):
        if self.fail == src["source_id"]:
            raise TimeoutError()
        return self.data


@pytest.fixture
def cfg():
    c = yaml.safe_load((ROOT / "config/cities/omsk.yaml").read_text())
    c["sources"] = c["sources"][:1]
    return c


def test_sessions(cfg, tmp_path):
    c = collect(cfg, {}, Client(), NOW)
    assert len(c.events) == 1 and len(c.occurrences) == 2
    assert {o.status for o in c.occurrences} == {"scheduled", "cancelled"}
    m = export(c, tmp_path)
    assert Catalog.model_validate_json((tmp_path / m.url).read_text()) == c
    assert json.loads((tmp_path / "manifest.json").read_text())["sha256"] == m.sha256
    assert c.occurrences[0].starts_at.utcoffset().total_seconds() == 21600


def test_stability(cfg):
    state = {}
    client = Client()
    before = collect(cfg, state, client, NOW)
    client.data = FIX.replace(b"18:00", b"17:30").replace("спектакль".encode(), b"abc")
    after = collect(cfg, state, client, NOW)
    assert [o.id for o in before.occurrences] == [o.id for o in after.occurrences]
    assert before.events[0].id == after.events[0].id


def test_two_sources_and_failure(cfg):
    client = Client()
    state = {}
    cfg["sources"].append(
        cfg["sources"][0]
        | {
            "source_id": "two",
            "homepage": "https://example.org/",
            "feed_url": "https://example.org/list/",
        }
    )
    c = collect(cfg, state, client, NOW)
    assert len(c.occurrences) == 2
    assert all(len(o.source_refs) == 2 for o in c.occurrences)
    client.fail = "two"
    d = collect(cfg, state, client, NOW)
    assert d.sources_status[-1].status == "stale"
    assert len(d.occurrences) == 2


def test_all_failed(cfg):
    client = Client()
    client.fail = "drama"
    with pytest.raises(ValueError):
        collect(cfg, {}, client, NOW)


def test_missing(cfg):
    cfg["sources"][0]["status"] = "complete"
    client = Client()
    state = {}
    collect(cfg, state, client, NOW)
    client.data = (
        FIX.split(b'<div class="item"')[0]
        + b'<div class="item"'
        + FIX.split(b'<div class="item"')[1]
        + b"</div>"
    )
    for i in range(3):
        c = collect(cfg, state, client, NOW)
        assert any(o.unconfirmed for o in c.occurrences) == (i == 2)


def test_pagination(cfg):
    client = Client()
    client.data = FIX + b'<a rel="next" href="/page2"></a>'
    rows, limited = SourceAdapter(cfg["defaults"] | cfg["sources"][0]).collect(
        client, 1
    )
    assert limited and len(rows) == 2


def test_museum(cfg):
    client = Client()
    client.data = """<article class="exhibition-card"><span class="exhibition-card__date">2 декабря 2029 — 3 января 2030</span><h2><a href="/art">Экспозиция</a></h2></article>""".encode()
    cfg["sources"][0]["adapter_type"] = "vrubel"
    o = collect(cfg, {}, client, NOW).occurrences[0]
    assert (
        o.date_precision == "interval"
        and o.starts_at is None
        and o.ends_at.year == 2030
    )


def test_concert(cfg):
    client = Client()
    client.data = """<div class="afisha__item"><p class="afisha__info-title">Тест</p><p class="afisha__date">30 января 2030 19:00</p><a class="afisha__item__pseudo-link" href="/afisha/1/"></a><div class="afisha__footer"><a href="/booking/1/">Купить</a></div></div>""".encode()
    cfg["sources"][0]["adapter_type"] = "omfil"
    assert (
        collect(cfg, {}, client, NOW).occurrences[0].ticket_url.endswith("/booking/1/")
    )


def test_norm():
    assert norm("  Ёж   И  ёлка") == "еж и елка"
    assert price("от 1 200 ₽") == ("from", 120000, None)
    assert price("500–900 руб.") == ("range", 50000, 90000)
    assert price("неизвестно") == ("unknown", None, None)
    assert price("Бесплатно")[0] == "free"
    assert (
        canonical("/a?utm_source=x&id=ab#hi", "https://example.org")
        == "https://example.org/a?id=ab"
    )


@pytest.mark.parametrize(
    "url",
    [
        "file:///etc/hosts",
        "http://[::1]/",
        "http://127.1/",
        "https://127.0.0.1/",
        "http://169.254.169.254/",
        "https://name:pass@example.org/",
        "https://localhost/",
    ],
)
def test_bad_urls(url):
    with pytest.raises(ValueError):
        canonical(url)


def test_retry(monkeypatch, tmp_path):
    import collector.network as n

    monkeypatch.setattr(n, "check_host", lambda _: None)
    delays = []
    monkeypatch.setattr(n.time, "sleep", delays.append)
    f = Fetcher(tmp_path)
    replies = iter(
        [
            httpx.Response(429, headers={"Retry-After": "4"}),
            httpx.Response(200, content=b"OK"),
        ]
    )
    f.client = httpx.Client(transport=httpx.MockTransport(lambda req: next(replies)))
    assert f.request("https://example.org/", 0) == b"OK" and 4 in delays


def test_public(cfg):
    with pytest.raises(ValueError):
        collect(cfg, {}, Client(), NOW, public=True)


def test_ogik_open_end(cfg):
    adapter = SourceAdapter(
        cfg["defaults"] | cfg["sources"][0] | {"adapter_type": "ogik"}
    )
    template = '<li class="event-card"><p class="event-card__title">Тест</p><p class="event-card__duration">{}</p></li>'
    data = (
        template.format("с 5 мая 2030") + template.format("с 6 мая 2030 по 8 мая 2030")
    ).encode()
    rows, _ = adapter.parse(data)
    assert len(rows) == 1 and rows[0]["end"].day == 8


def test_feeds(cfg):
    for kind, body in [
        (
            "ics",
            "BEGIN:VCALENDAR\nVERSION:2.0\nBEGIN:VEVENT\nSUMMARY:Test\nUID:1\nDTSTART:20300102T120000Z\nEND:VEVENT\nEND:VCALENDAR",
        ),
        (
            "jsonld",
            '<script type="application/ld+json">{"@type":"Event","startDate":"2030-01-02T18:00+06:00","name":"Test"}</script>',
        ),
        (
            "rss",
            "<rss><channel><item><title>Test</title><link>https://example.org/a</link><startDate>2030-01-02T12:00Z</startDate></item></channel></rss>",
        ),
    ]:
        adapter = SourceAdapter(
            cfg["defaults"] | cfg["sources"][0] | {"adapter_type": kind}
        )
        rows, _ = adapter.parse(body.encode())
        assert len(rows) == 1 and rows[0]["start"].hour == 18


def test_drop_guard(cfg):
    with pytest.raises(ValueError, match="сокращение"):
        collect(cfg, {"count": 100}, Client(), NOW)


def test_conflict_favors_official(cfg):
    class TwoFeeds:
        def get(self, url, src):
            return (
                FIX
                if src["source_id"] == "drama"
                else FIX.replace("Отмена".encode(), b"")
            )

    cfg["sources"].append(
        cfg["sources"][0]
        | {
            "source_id": "two",
            "priority": 10,
            "homepage": "https://example.org/",
            "feed_url": "https://example.org/list/",
        }
    )
    state = {}
    c = collect(cfg, state, TwoFeeds(), NOW)
    assert len(state["conflicts"]) == 1
    assert len(c.aliases) == 2
    assert any(o.status == "cancelled" for o in c.occurrences)


def test_separate_city(cfg):
    cfg["city"].update(id="fixture", name="Тест", timezone="Europe/Moscow")
    cfg["defaults"].update(city_id="fixture", timezone="Europe/Moscow")
    data = collect(cfg, {}, Client(), NOW)
    assert data.city_id == "fixture"
    assert data.occurrences[0].starts_at.utcoffset().total_seconds() == 10800


def test_incompatible_contract(cfg):
    import jsonschema
    from collector.pipeline import validate

    doc = json.loads(validate(collect(cfg, {}, Client(), NOW)))
    schema = json.loads((ROOT / "schemas/catalog.json").read_text())
    for version in [2, None]:
        if version:
            doc["schema_version"] = version
        else:
            del doc["schema_version"]
        with pytest.raises(jsonschema.ValidationError):
            jsonschema.validate(doc, schema)
