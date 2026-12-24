package com.tangbao.cookiehelper;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

public class NetScanPlanTest {

    @Test
    public void computesPrivatePrefixesAndHosts() {
        List<String> prefixes = NetScanPlan.privatePrefixes(
                Arrays.asList("192.168.1.24", "10.0.0.2", "8.8.8.8", "127.0.0.1", "172.20.1.3"));
        assertTrue(prefixes.contains("192.168.1"));
        assertTrue(prefixes.contains("10.0.0"));
        assertTrue(prefixes.contains("172.20.1"));
        assertFalse(prefixes.contains("8.8.8"));
        assertFalse(prefixes.contains("127.0.0"));
        assertEquals(254, NetScanPlan.hostsIn24("192.168.1").size());
    }

    @Test
    public void parsesManualEndpointsAndPorts() {
        assertArrayEquals(new String[]{"192.168.1.5", "8080"},
                NetScanPlan.parseManualEndpoint("192.168.1.5", 8080));
        assertArrayEquals(new String[]{"192.168.1.5", "9000"},
                NetScanPlan.parseManualEndpoint("http://192.168.1.5:9000/", 8080));
        assertNull(NetScanPlan.parseManualEndpoint("999.1.1.1", 8080));
        assertNull(NetScanPlan.parseManualEndpoint("192.168.1.5:abc", 8080));
        assertEquals(8080, NetScanPlan.parsePort("bad", 8080));
        assertEquals(9090, NetScanPlan.parsePort("9090", 8080));
    }
}
