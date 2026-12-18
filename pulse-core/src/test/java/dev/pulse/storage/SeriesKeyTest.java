package dev.pulse.storage;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SeriesKeyTest {
    @Test
    void globMatching() {
        assertThat(SeriesKey.globMatches("zone_*", "zone_tdr1q")).isTrue();
        assertThat(SeriesKey.globMatches("zone_*", "zones")).isFalse();
        assertThat(SeriesKey.globMatches("*", "anything")).isTrue();
        assertThat(SeriesKey.globMatches("a*b*c", "aXXbYYc")).isTrue();
        assertThat(SeriesKey.globMatches("a*b*c", "aXXbYY")).isFalse();
        assertThat(SeriesKey.globMatches("exact", "exact")).isTrue();
    }

    @Test
    void rejectsSeparatorInNames() {
        assertThatThrownBy(() -> new Point("a|b", "f", 0, 0)).isInstanceOf(IllegalArgumentException.class);
    }
}
