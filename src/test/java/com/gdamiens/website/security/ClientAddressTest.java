package com.gdamiens.website.security;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ClientAddressTest {

    @Test
    void anIpv4AddressIsCountedWhole() {
        assertThat(ClientAddress.network("203.0.113.1")).isEqualTo("203.0.113.1");
        assertThat(ClientAddress.network("::ffff:203.0.113.1")).isEqualTo("203.0.113.1");
    }

    @Test
    void theIpv6AddressesOfASubscriberAreOne() {
        String network = ClientAddress.network("2001:db8:1:2:3:4:5:6");
        assertThat(ClientAddress.network("2001:db8:1:2::9")).isEqualTo(network);
        assertThat(ClientAddress.network("2001:0DB8:0001:0002:ffff:0:0:1")).isEqualTo(network);
        assertThat(ClientAddress.network("2001:db8:1:3::9")).isNotEqualTo(network);
    }

    @Test
    void theGroupsLeftOutAreZeros() {
        String network = ClientAddress.network("2001:db8:0:0:1:2:3:4");
        assertThat(ClientAddress.network("2001:db8::1:2:3:4")).isEqualTo(network);
        assertThat(ClientAddress.network("2001:db8::")).isEqualTo(network);
        // "::" for the third group only: the fourth is 5
        assertThat(ClientAddress.network("2001:db8::5:1:2:3:4")).isEqualTo(ClientAddress.network("2001:db8:0:5:9:9:9:9"));
        assertThat(ClientAddress.network("::1")).isEqualTo(ClientAddress.network("0:0:0:0:0:0:0:1"));
        assertThat(ClientAddress.network("fe80::1%eth0")).isEqualTo(ClientAddress.network("fe80::2"));
    }

    @Test
    void whatIsNoAddressIsKept() {
        assertThat(ClientAddress.network(null)).isNull();
        assertThat(ClientAddress.network("unknown")).isEqualTo("unknown");
    }
}
