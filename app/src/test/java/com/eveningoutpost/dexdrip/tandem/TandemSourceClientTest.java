package com.eveningoutpost.dexdrip.tandem;

import com.eveningoutpost.dexdrip.RobolectricTestWithConfig;

import org.json.JSONObject;
import org.junit.Test;

import java.util.TimeZone;

import static com.google.common.truth.Truth.assertThat;

public class TandemSourceClientTest extends RobolectricTestWithConfig {

    @Test
    public void picksNewestEventWithIob() throws Exception {
        final JSONObject json = new JSONObject("{\"events\":["
                + "{\"eventCode\":20,\"sequenceNumber\":5,\"pumpDateTime\":\"2026-12-11T08:00:00\",\"eventProperties\":{\"iob\":2.5}},"
                + "{\"eventCode\":16,\"sequenceNumber\":7,\"pumpDateTime\":\"2026-12-11T09:30:00\",\"eventProperties\":{\"IOB\":1.25}},"
                + "{\"eventCode\":3,\"sequenceNumber\":9,\"pumpDateTime\":\"2026-12-11T10:00:00\",\"eventProperties\":{\"rate\":1}}"
                + "],\"clockChanges\":[]}");
        final TandemSourceClient.IobSnapshot snap = TandemSourceClient.parseLatestIob(json, TimeZone.getTimeZone("UTC"));
        assertThat(snap.iob).isEqualTo(1.25);
        assertThat(snap.timestamp).isEqualTo(1796981400000L);
    }

    @Test
    public void noIobEventsGivesNull() throws Exception {
        final JSONObject json = new JSONObject("{\"events\":[{\"eventCode\":3,\"pumpDateTime\":\"2026-12-11T10:00:00\",\"eventProperties\":{}}]}");
        assertThat(TandemSourceClient.parseLatestIob(json, TimeZone.getTimeZone("UTC"))).isNull();
    }
}
