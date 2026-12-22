package net.analyse.core.model;

import net.analyse.core.json.Json;

public class StatEvent extends IngestEvent {
    public String statName;

    public Double value;

    public StatEvent() {}

    public StatEvent(Player player, String statName, double value) {
        this.player = player;
        this.statName = statName;
        this.value = value;
    }

    @Override
    protected String type() {
        return "stat";
    }

    @Override
    protected void writeFields(Json.Obj o) {
        o.str("stat_name", statName);
        o.num("value", value);
    }
}
