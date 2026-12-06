"""Schalter für den Wandpanel-Betrieb: "Bildschirm bleibt an", Standby jetzt, Standby automatisch."""

from __future__ import annotations

from typing import Any

from homeassistant.components.switch import SwitchEntity
from homeassistant.config_entries import ConfigEntry
from homeassistant.const import EntityCategory
from homeassistant.core import HomeAssistant
from homeassistant.helpers.entity_platform import AddEntitiesCallback

from .entity import PocketEntity


async def async_setup_entry(hass: HomeAssistant, entry: ConfigEntry, async_add_entities: AddEntitiesCallback) -> None:
    c = entry.runtime_data
    async_add_entities([
        PocketSwitch(c, "screen_keep_on", "mdi:monitor-lock", "/screen/keep_on?value={v}", EntityCategory.CONFIG),
        # Standby = schwarzes Bild (oder gedimmte Uhr) bei kleinster Helligkeit; Antippen weckt
        PocketSwitch(c, "standby", "mdi:sleep", "/standby?on={v}", None),
        PocketSwitch(c, "standby_auto", "mdi:timer-sand", "/standby/config?auto={v}", EntityCategory.CONFIG),
        # Matter-Server (matter.js) neben HA; HA-Integration "Matter" danach mit ws://127.0.0.1:5580/ws
        PocketSwitch(c, "matter_enabled", "mdi:home-automation", "/matter?on={v}", EntityCategory.CONFIG),
    ])


class PocketSwitch(PocketEntity, SwitchEntity):
    def __init__(self, coordinator, key: str, icon: str, path: str, category: EntityCategory | None) -> None:
        super().__init__(coordinator, key)
        self._attr_icon = icon
        self._attr_entity_category = category
        self._path = path

    @property
    def is_on(self) -> bool | None:
        v = self.data.get(self._key)
        return None if v is None else bool(v)

    async def async_turn_on(self, **kwargs: Any) -> None:
        await self.coordinator.async_post(self._path.format(v=1))

    async def async_turn_off(self, **kwargs: Any) -> None:
        await self.coordinator.async_post(self._path.format(v=0))
