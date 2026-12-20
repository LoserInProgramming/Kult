from datetime import date
from typing import Literal
from pydantic import BaseModel, ConfigDict, AwareDatetime, Field, model_validator


class Record(BaseModel):
    model_config = ConfigDict(extra="forbid")


class City(Record):
    id: str
    name: str
    timezone: str
    currency: str


class Venue(Record):
    id: str
    city_id: str
    name: str
    address: str | None = None
    coordinates: tuple[float, float] | None = None


class Reference(Record):
    source_id: str
    external_id: str | None = None
    canonical_url: str
    fetched_at: AwareDatetime
    observed_fields: list[str]


class Event(Record):
    id: str
    city_id: str
    title: str = Field(min_length=1, max_length=500)
    normalized_title: str
    short_description: str = ""
    categories: list[str] = Field(min_length=1)
    tags: list[str] = []
    organizer: str
    venue_id: str
    image_url: str | None = None
    image_rights: str = "none"
    age_rating: str | None = None
    social_opportunity: bool = False
    source_refs: list[Reference]
    created_at: AwareDatetime
    updated_at: AwareDatetime


class Occurrence(Record):
    id: str
    event_id: str
    venue_id: str
    starts_at: AwareDatetime | None = None
    ends_at: AwareDatetime | None = None
    date_precision: Literal["day", "minute", "interval"]
    local_date: date
    timezone: str
    status: Literal["scheduled", "postponed", "cancelled", "unknown"] = "scheduled"
    ticket_url: str | None = None
    registration_url: str | None = None
    price_min_minor: int | None = Field(default=None, ge=0)
    price_max_minor: int | None = Field(default=None, ge=0)
    currency: str = "RUB"
    price_type: Literal["free", "fixed", "from", "range", "unknown"] = "unknown"
    availability: Literal["unknown", "available", "sold_out"] = "unknown"
    last_seen_at: AwareDatetime
    last_verified_at: AwareDatetime
    source_refs: list[Reference] = Field(min_length=1)
    stale: bool = False
    unconfirmed: bool = False

    @model_validator(mode="after")
    def consistent(self):
        low, high = self.price_min_minor, self.price_max_minor
        if self.price_type == "unknown" and (low is not None or high is not None):
            raise ValueError("unknown price")
        if self.price_type != "unknown" and low is None:
            raise ValueError("missing price")
        if self.price_type == "free" and low != 0:
            raise ValueError("not free")
        if high is not None and (low is None or high < low):
            raise ValueError("range")
        if self.date_precision == "minute" and not self.starts_at:
            raise ValueError("time")
        if self.date_precision == "interval" and not self.ends_at:
            raise ValueError("end")
        return self


class Report(Record):
    source_id: str
    name: str
    status: str
    count: int
    duration_ms: int
    last_success: AwareDatetime | None = None
    error: str | None = None
    limitations: str = ""


class Catalog(Record):
    schema_version: Literal[1] = 1
    generated_at: AwareDatetime
    city_id: str
    city: City
    sources_status: list[Report]
    events: list[Event]
    occurrences: list[Occurrence] = Field(min_length=1)
    venues: list[Venue]
    aliases: dict[str, str] = {}


class Manifest(Record):
    schema_version: Literal[1] = 1
    generated_at: AwareDatetime
    city_id: str
    url: str
    sha256: str = Field(pattern="^[0-9a-f]{64}$")
    events: int
    occurrences: int
