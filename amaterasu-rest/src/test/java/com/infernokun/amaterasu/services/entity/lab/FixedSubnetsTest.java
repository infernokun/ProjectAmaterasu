package com.infernokun.amaterasu.services.entity.lab;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class FixedSubnetsTest {
    @Test
    void readsTheSubnetsAComposeFileFixes() {
        String compose = "services:\n  web: {image: x}\nnetworks:\n  front: {}\n  lab:\n    ipam:\n      config:\n"
                + "        - subnet: 10.210.5.0/24\n        - subnet: fd00:5::/64\n";
        assertThat(FixedSubnets.of(compose)).containsExactly("10.210.5.0/24", "fd00:5::/64");
        assertThat(FixedSubnets.of("services: {web: {image: x}}")).isEmpty();
        assertThat(FixedSubnets.of("not: [yaml")).isEmpty();
    }

    @Test
    void subnetsOverlapWhenOneHoldsAnyAddressOfTheOther() {
        assertThat(FixedSubnets.overlap("10.210.5.0/24", "10.210.5.0/24")).isTrue();
        assertThat(FixedSubnets.overlap("10.210.0.0/16", "10.210.5.0/24")).isTrue();
        assertThat(FixedSubnets.overlap("10.210.5.0/24", "10.210.6.0/24")).isFalse();
        assertThat(FixedSubnets.overlap("fd00:5::/64", "fd00:5::/48")).isTrue();
        assertThat(FixedSubnets.overlap("10.210.5.0/24", "fd00:5::/64")).isFalse();
        // Never a name: nothing is looked up
        assertThat(FixedSubnets.overlap("abc/24", "abc/24")).isFalse();
    }
}
