package app.keelbridge;

import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;

public class PublicHarness {
    private static int passed = 0;
    private static int failed = 0;

    private static void check(String name, boolean ok) {
        if (ok) { passed++; System.out.println("PASS " + name); }
        else { failed++; System.out.println("FAIL " + name); }
    }

    public static void main(String[] args) throws Exception {
        // PillZone
        PillZone.setZones(Arrays.asList(
                new PillZone.Zone("pill", 0.70, 0.80, 0.95, 0.88),
                new PillZone.Zone("keyboard", 0.58, 0.80, 0.68, 0.88)));
        check("pill point inside refused", PillZone.checkPoint(0.80, 0.84, 0.01, 0.01) != null);
        check("pill margin refused", PillZone.checkPoint(0.695, 0.84, 0.01, 0.01) != null);
        check("clear point allowed", PillZone.checkPoint(0.20, 0.20, 0.01, 0.01) == null);
        check("path crossing refused", PillZone.checkPath(
                new double[][]{{0.10, 0.84}, {0.99, 0.84}}, 0.0, 0.0) != null);
        check("clear path allowed", PillZone.checkPath(
                new double[][]{{0.10, 0.20}, {0.90, 0.20}}, 0.0, 0.0) == null);
        check("multi path crossing refused", PillZone.checkPaths(
                new double[][][]{{{0.1, 0.1}, {0.2, 0.2}}, {{0.6, 0.84}, {0.65, 0.84}}},
                0.0, 0.0) != null);
        PillZone.clear();
        check("cleared zones allow point", PillZone.checkPoint(0.80, 0.84, 0.01, 0.01) == null);
        PillZone.setZones(Collections.emptyList());

        // OwnerMessages
        File tmp = Files.createTempFile("owner-messages", ".txt").toFile();
        tmp.delete();
        OwnerMessages q = new OwnerMessages(tmp);
        check("owner empty rejected", q.add("  ") == -1);
        StringBuilder longText = new StringBuilder();
        for (int i = 0; i < OwnerMessages.MAX_CHARS + 1; i++) longText.append('x');
        check("owner too-long rejected", q.add(longText.toString()) == -2);
        long id1 = q.add("stop, do the other thing");
        long id2 = q.add("second");
        check("owner ids monotonic", id1 == 1 && id2 == 2);
        check("owner listSince", q.listSince(id1).size() == 1
                && q.listSince(id1).get(0).text.equals("second"));
        OwnerMessages reopened = new OwnerMessages(tmp);
        check("owner persistence", reopened.pending() == 2 && reopened.latestId() == 2);
        check("owner ack", reopened.ack(id2) == 2 && reopened.pending() == 0);
        OwnerMessages afterAck = new OwnerMessages(tmp);
        check("owner id survives ack-all", afterAck.add("third") == 3);
        tmp.delete();

        // License: keys supplied by run_java_tests.sh via generator.
        String perpetual = args[0];
        String subscription = args[1];
        String expired = args[2];
        License.Result p = License.verify(perpetual);
        check("perpetual pro key unlocks", p.valid && p.pro && "perpetual".equals(p.kind));
        License.Result s = License.verify(subscription);
        check("active subscription unlocks", s.valid && s.pro && "subscription".equals(s.kind));
        License.Result e = License.verify(expired);
        check("expired subscription locks pro only", e.valid && !e.pro
                && e.error.contains("Free unchanged"));
        String tampered = perpetual.substring(0, perpetual.length() - 2)
                + (perpetual.endsWith("AA") ? "BB" : "AA");
        check("tampered key rejected", !License.verify(tampered).valid);
        check("garbage key rejected", !License.verify("not-a-key").valid);
        check("empty key rejected", !License.verify("").valid);

        System.out.println("Java harness: " + passed + "/" + (passed + failed) + " passed");
        if (failed > 0) System.exit(1);
    }
}
