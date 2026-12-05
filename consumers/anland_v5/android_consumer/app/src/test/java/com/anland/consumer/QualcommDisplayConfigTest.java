package com.anland.consumer;

import org.junit.Test;

import java.util.Locale;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class QualcommDisplayConfigTest {
    @Test
    public void successiveSwitchesRestoreTheOriginalConfig() {
        Commands commands = new Commands();
        QualcommDisplayConfig display = new QualcommDisplayConfig(commands);

        assertTrue(display.switchMode(11, 2560, 1600, 120000, () -> true));
        assertEquals(2, commands.active);
        assertTrue(display.switchMode(11, 2560, 1600, 144000, () -> true));
        assertEquals(1, commands.active);
        display.restore();
        assertEquals(0, commands.active);
        assertEquals(3, commands.writes);
    }

    @Test
    public void restoreDoesNotWriteToAReplacementDisplay() {
        Commands commands = new Commands();
        QualcommDisplayConfig display = new QualcommDisplayConfig(commands);

        assertTrue(display.switchMode(11, 2560, 1600, 120000, () -> true));
        commands.connector = "11 200";
        display.restore();
        assertEquals(1, commands.writes);
    }

    @Test
    public void rejectsUnverifiedInterfacesAndMismatchedHardwareModes() {
        Commands commands = new Commands();
        QualcommDisplayConfig display = new QualcommDisplayConfig(commands);

        commands.hash = "0000000000000000000000000000000000000000";
        assertFalse(display.switchMode(11, 2560, 1600, 120000, () -> true));
        commands.hash = Commands.HASH;
        commands.height = 1080;
        assertFalse(display.switchMode(11, 2560, 1600, 120000, () -> true));
        assertEquals(0, commands.writes);
    }

    @Test
    public void restoresAWriteThatRacedCancellation() {
        Commands commands = new Commands();
        QualcommDisplayConfig display = new QualcommDisplayConfig(commands);

        assertFalse(display.switchMode(11, 2560, 1600, 120000, () -> commands.writes == 0));
        assertEquals(0, commands.active);
        assertEquals(2, commands.writes);
    }

    @Test
    public void parsesIndentedMultiLineServiceCallDumps() {
        Commands commands = new Commands();
        // AOSP indents the hex lines of a multi-line Parcel dump; the words needed to
        // validate the mode are spread over both offset lines.
        commands.indent = "    ";
        QualcommDisplayConfig display = new QualcommDisplayConfig(commands);

        assertTrue(display.switchMode(11, 2560, 1600, 144000, () -> true));
        assertEquals(1, commands.active);
        display.restore();
        assertEquals(0, commands.active);
    }

    private static final class Commands implements SuCommand.CommandRunner {
        static final String HASH = "adb3c1078c24e0ad286a2c530e85c3727f8b4240";
        String connector = "11 4632668577682430741";
        String hash = HASH;
        String indent = "";
        int height = 1600;
        int active;
        int writes;

        @Override public SuCommand.CommandResult run(String command, long timeoutMs) {
            assertTrue(timeoutMs > 0);
            String output;
            if (command.startsWith("cmd display get-displays")) {
                output = connector;
            } else if (command.startsWith("dumpsys SurfaceFlinger")) {
                assertTrue(command.contains("id" + connector.split(" ")[1]));
                output = "    {id=1, hwcId=1, resolution=2560x1600, vsyncRate=144.00 Hz, dpi=1}\n"
                        + "    {id=2, hwcId=2, resolution=2560x1600, vsyncRate=120.00 Hz, dpi=1}\n";
            } else {
                String[] args = command.split(" ");
                switch (Integer.parseInt(args[3])) {
                    case 16777215:
                        output = parcel(12);
                        break;
                    case 16777214:
                        StringBuilder words = new StringBuilder("Result: Parcel(00000000 00000028 ");
                        for (int i = 0; i < hash.length(); i += 2)
                            words.append(String.format(Locale.ROOT, "%08x ", hash.charAt(i) | hash.charAt(i + 1) << 16));
                        output = words.append("00000000 )").toString();
                        break;
                    case 49:
                        assertEquals(connector.split(" ")[1], args[5]);
                        output = parcel(2);
                        break;
                    case 5:
                        assertEquals("2", args[5]);
                        output = parcel(active);
                        break;
                    case 6:
                        assertEquals("2", args[5]);
                        active = Integer.parseInt(args[7]);
                        writes++;
                        output = "Result: Parcel(00000000 '....')";
                        break;
                    case 7:
                        assertEquals("2", args[7]);
                        int period = args[5].equals("1") ? 6944444 : 8333333;
                        output = String.format(Locale.ROOT, "Result: Parcel(\n"
                                + indent + "0x00000000: 00000000 00000001 00000020 %08x '................'\n"
                                + indent + "0x00000010: 00000a00 %08x 4351c13d 436f0f0f '................'\n"
                                + indent + ")", period, height);
                        break;
                    default:
                        throw new AssertionError(command);
                }
            }
            return new SuCommand.CommandResult(0, output, "", false, false, false);
        }

        private static String parcel(int value) {
            return String.format(Locale.ROOT, "Result: Parcel(00000000 %08x '........')", value);
        }
    }
}
