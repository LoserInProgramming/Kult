import hashlib
import json
import re
import time
from datetime import datetime, time as wall_time
from zoneinfo import ZoneInfo
from pathlib import Path
import jsonschema
from .adapters import clean, norm, price, SourceAdapter
from .model import Event, Occurrence, Reference, Venue, Catalog, Report, Manifest

ROOT = Path(__file__).resolve().parents[1]


def uid(*keys):
    return hashlib.sha256(
        json.dumps(keys, ensure_ascii=False, default=str).encode()
    ).hexdigest()[:24]


def active(o, now):
    if o.ends_at:
        return o.ends_at >= now
    if o.starts_at:
        return o.starts_at >= now
    return o.local_date >= now.astimezone(ZoneInfo(o.timezone)).date()


def normalize(row, src, cfg, now, registry):
    zone = ZoneInfo(src["timezone"])
    city = src["city_id"]
    sid = src["source_id"]
    name = clean(row["venue"])
    venue = Venue(
        id=uid(city, norm(name)), city_id=city, name=name, address=row.get("address")
    )
    title = clean(row["title"])
    start = row["start"]
    end = row.get("end")
    day = start.date() if isinstance(start, datetime) else start
    if end and not isinstance(end, datetime):
        end = datetime.combine(end, wall_time(23, 59, 59), zone)
    ref = Reference(
        source_id=sid,
        external_id=row.get("external"),
        canonical_url=row["url"],
        fetched_at=now,
        observed_fields=sorted(k for k, v in row.items() if v),
    )
    urlkey = (
        uid(city, row["url"], venue.id)
        if row["url"] != src["feed_url"] and src["adapter_type"] != "omfil"
        else uid(city, norm(title), venue.id)
    )
    key = uid(city, sid, ref.external_id) if ref.external_id else uid(urlkey, start)
    eid, oid, created = registry.setdefault(
        key, [uid("event", urlkey), uid("occ", key), now.isoformat()]
    )
    cats = src["categories"] + [
        k for k, v in cfg["rules"].items() if re.search(v, norm(title))
    ]
    tags = row.get("tags", [])
    info = cfg.get("overrides", {}).get(row["url"], {})
    tags = info.get("tags", tags)
    event = Event(
        id=eid,
        city_id=city,
        title=title,
        normalized_title=norm(title),
        categories=info.get("categories", sorted(set(cats))),
        tags=tags,
        organizer=src["name"],
        venue_id=venue.id,
        age_rating=row.get("age") or None,
        social_opportunity=bool(
            set(tags) & {"discussion", "interactive", "group", "open"}
        ),
        source_refs=[ref],
        created_at=created,
        updated_at=now,
    )
    kind, low, high = price(row.get("amount", ""))
    occ = Occurrence(
        id=oid,
        event_id=eid,
        venue_id=venue.id,
        starts_at=start if isinstance(start, datetime) else None,
        ends_at=end,
        date_precision="interval"
        if end and end.date() != day
        else "minute"
        if isinstance(start, datetime)
        else "day",
        local_date=day,
        timezone=src["timezone"],
        status=row.get("status", "scheduled"),
        ticket_url=row.get("ticket"),
        registration_url=row.get("registration"),
        price_type=kind,
        price_min_minor=low,
        price_max_minor=high,
        currency=cfg["city"]["currency"],
        availability=row.get("availability", "unknown"),
        last_seen_at=now,
        last_verified_at=now,
        source_refs=[ref],
    )
    return {
        "event": event.model_dump(mode="json"),
        "occ": occ.model_dump(mode="json"),
        "venue": venue.model_dump(mode="json"),
        "miss": 0,
    }


def merge(records, state, priorities, now):
    by_url, by_title, events, venues, occs = {}, {}, {}, {}, {}
    aliases = state.setdefault("aliases", {})
    conflicts = []

    def rank(r):
        o = r["occ"]
        return (
            o["stale"],
            -priorities[o["source_refs"][0]["source_id"]],
            -datetime.fromisoformat(o["last_verified_at"]).timestamp(),
            o["id"],
        )

    for r in sorted(records, key=rank):
        e = Event(**r["event"])
        o = Occurrence(**r["occ"])
        if not active(o, now):
            continue
        v = Venue(**r["venue"])
        ref = o.source_refs[0]
        when = (v.id, o.local_date, o.starts_at, o.ends_at)
        u = (ref.canonical_url, *when)
        t = (e.normalized_title, *when)
        old = (
            by_url.get(u)
            if ref.canonical_url != state["feeds"][ref.source_id]
            else None
        )
        if not old and o.starts_at:
            old = by_title.get(t)
        if (
            old
            and ref.source_id in {s.source_id for s in old.source_refs}
            and old.id != o.id
        ):
            old = None
        if old:
            if old.id != o.id:
                aliases[o.id] = old.id
            if (old.price_min_minor, old.status) != (o.price_min_minor, o.status):
                conflicts.append([old.id, o.id])
            old.source_refs.append(ref)
            e = events[old.event_id]
            e.source_refs.append(ref)
            continue
        # Resolve previous merges even when one source has gone offline.
        if o.id in aliases and aliases[o.id] not in occs:
            o.id = aliases[o.id]
        if o.id in occs:
            continue
        by_url[u] = by_title[t] = o
        venues[v.id] = v
        if e.id in events:
            events[e.id].source_refs.append(ref)
        else:
            events[e.id] = e
        occs[o.id] = o
    state["conflicts"] = conflicts
    return [sorted(d.values(), key=lambda x: x.id) for d in (events, occs, venues)]


def collect(cfg, state, client, now, public=False):
    records = []
    reports = []
    priorities = {}
    state.setdefault("feeds", {})
    for entry in cfg["sources"]:
        src = cfg["defaults"] | entry
        sid = src["source_id"]
        if not src["enabled"] or (public and not src["redistribution_reviewed"]):
            continue
        if (
            src["city_id"] != cfg["city"]["id"]
            or src["timezone"] != cfg["city"]["timezone"]
        ):
            raise ValueError("Источник принадлежит другому городу или часовой зоне")
        if src["access_policy"] not in ("public_html_facts_only", "licensed_feed"):
            raise ValueError("Не проверены условия доступа")
        state["feeds"][sid] = src["feed_url"]
        priorities[sid] = src["priority"]
        start = time.monotonic()
        old = state.setdefault("sources", {}).get(sid, {"rows": {}, "last": None})
        rows = old["rows"]
        error = None
        try:
            raw, limit = SourceAdapter(src).collect(client, cfg["max_pages"])
            registry = state.setdefault("registry", {}).copy()
            batch = [normalize(row, src, cfg, now, registry) for row in raw]
            updated = {r["occ"]["id"]: r for r in batch}
            complete = not limit and src["status"] == "complete"
            for key, r in rows.items():
                if key not in updated and active(Occurrence(**r["occ"]), now):
                    r["miss"] += int(complete)
                    r["occ"]["stale"] = True
                    r["occ"]["unconfirmed"] = r["miss"] >= 3
                    updated[key] = r
            rows = updated
            state["registry"] = registry
            state["sources"][sid] = {"rows": rows, "last": now.isoformat()}
            status = "ok" if complete else "limit" if limit else "partial"
        except Exception as exc:
            status = "stale" if rows else "error"
            error = type(exc).__name__
            for r in rows.values():
                r["occ"]["stale"] = True
        records.extend(rows.values())
        reports.append(
            Report(
                source_id=sid,
                name=src["name"],
                status=status,
                count=sum(active(Occurrence(**r["occ"]), now) for r in rows.values()),
                last_success=state["sources"].get(sid, old)["last"],
                error=error,
                duration_ms=int(1000 * (time.monotonic() - start)),
                limitations=src.get("limitations", ""),
            )
        )
    events, occurrences, venues = merge(records, state, priorities, now)
    state["reports"] = [r.model_dump(mode="json") for r in reports]
    if not any(not o.stale for o in occurrences):
        raise ValueError("Нет подтверждённых будущих сеансов. Новый снимок не создан.")
    if len(occurrences) < state.get("count", 0) * cfg["min_ratio"]:
        raise ValueError("Резкое сокращение каталога")
    state["count"] = len(occurrences)
    return Catalog(
        city_id=cfg["city"]["id"],
        city=cfg["city"],
        generated_at=now,
        sources_status=reports,
        events=events,
        occurrences=occurrences,
        venues=venues,
        aliases=state["aliases"],
    )


def write(path, data):
    path.parent.mkdir(exist_ok=True, parents=True)
    tmp = path.with_suffix(".tmp")
    tmp.write_bytes(data)
    tmp.replace(path)


def validate(model):
    sort = "catalog" if isinstance(model, Catalog) else "manifest"
    data = model.model_dump(mode="json")
    jsonschema.validate(
        data,
        json.loads((ROOT / "schemas" / f"{sort}.json").read_text()),
        format_checker=jsonschema.FormatChecker(),
    )
    return json.dumps(
        data, ensure_ascii=False, sort_keys=True, separators=(",", ":")
    ).encode()


def export(catalog, out):
    content = validate(catalog)
    if len(content) > 1_600_000:
        raise ValueError("Снимок превышает предел клиента 1 600 000 байт")
    digest = hashlib.sha256(content).hexdigest()
    manifest = Manifest(
        generated_at=catalog.generated_at,
        city_id=catalog.city_id,
        url=f"catalog-{digest}.json",
        sha256=digest,
        events=len(catalog.events),
        occurrences=len(catalog.occurrences),
    )
    metadata = validate(manifest)
    write(out / manifest.url, content)
    write(out / "manifest.json", metadata)
    return manifest
