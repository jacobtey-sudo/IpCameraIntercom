package uk.co.speedfox.intercomtest;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class CallEventTest {

    private static String event(String type, String state, String extra) {
        return "<EventNotificationAlert version=\"2.0\">\n"
                + "<channelID>1</channelID>\n"
                + extra
                + "<eventType>" + type + "</eventType>\n"
                + "<eventState>" + state + "</eventState>\n"
                + "</EventNotificationAlert>\n";
    }

    @Test
    public void ioActiveOnInput1IsCall() {
        assertTrue(IsapiClient.isCallEvent(event("IO", "active", "<inputIOPortID>1</inputIOPortID>\n")));
    }

    @Test
    public void ioActiveOnOtherInputIsNotCall() {
        assertFalse(IsapiClient.isCallEvent(event("IO", "active", "<inputIOPortID>2</inputIOPortID>\n")));
    }

    @Test
    public void ioInactiveIsNotCall() {
        assertFalse(IsapiClient.isCallEvent(event("IO", "inactive", "<inputIOPortID>1</inputIOPortID>\n")));
    }

    @Test
    public void videolossIsNotCall() {
        assertFalse(IsapiClient.isCallEvent(event("videoloss", "inactive", "")));
        assertFalse(IsapiClient.isCallEvent(event("videoloss", "active", "")));
    }

    @Test
    public void doorbellEventIsCall() {
        assertTrue(IsapiClient.isCallEvent(event("doorbell", "active", "")));
        assertFalse(IsapiClient.isCallEvent(event("doorbell", "inactive", "")));
    }

    @Test
    public void previousEventDoesNotLeakIntoCurrentOne() {
        String stream = event("IO", "active", "<inputIOPortID>1</inputIOPortID>\n")
                + event("videoloss", "inactive", "");
        assertFalse(IsapiClient.isCallEvent(stream));
    }

    @Test
    public void textFallbackIsCall() {
        assertTrue(IsapiClient.isCallEvent("doorbell"));
        assertFalse(IsapiClient.isCallEvent("motion detected"));
    }
}
