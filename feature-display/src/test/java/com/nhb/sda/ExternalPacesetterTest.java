package com.nhb.sda;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;

public class ExternalPacesetterTest {
    @Test public void keepsExactTimingsAcrossAdvertisedResolutions() {
        var current = new ModeSpec(2560, 1440, 60);
        var high = new ModeSpec(2560, 1440, 165);
        var otherSize = new ModeSpec(1920, 1080, 240);
        var fractional = new ModeSpec(2560, 1440, 59.94f);
        assertEquals(List.of(otherSize, fractional, current, high), ExternalPacesetter.modeChoices(
                List.of(current, otherSize, high, high, fractional, new ModeSpec(1920, 1080, 0))));
    }

    @Test public void distinguishesForcedOwnerFromActiveSource() {
        var initial = ExternalPacesetter.state("Scheduler:\n  pacesetterDisplayId=8\n  forcedPacesetterDisplayId=nullopt\n");
        assertEquals("", initial.forced());
        assertEquals("8", initial.source());
        assertNull(ExternalPacesetter.state("  pacesetterDisplayId=8"));
    }

    @Test public void rejectsAmbiguousNativeTransaction() {
        ByteBuffer instructions = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
        instructions.putInt(0, 0x52800001 | (84 << 5));
        instructions.putInt(4, 0xd65f03c0);
        assertEquals(84, ExternalPacesetter.immediate(instructions, 0, 8));
        instructions.putInt(4, 0x52800001 | (85 << 5));
        assertEquals(0, ExternalPacesetter.immediate(instructions, 0, 8));
    }

    @Test public void cleanDesktopChoicesRemovesSmallAndFractionalDuplicates() {
        var tiny = new ModeSpec(800, 600, 60);
        var cinema = new ModeSpec(1920, 1080, 24);
        var fractional = new ModeSpec(1920, 1080, 59.94f);
        var clean60 = new ModeSpec(1920, 1080, 60);
        var qhd120 = new ModeSpec(2560, 1440, 120);
        assertEquals(List.of(clean60, qhd120), ExternalPacesetter.cleanDesktopChoices(
                List.of(tiny, cinema, fractional, clean60, qhd120), clean60));
    }
}
