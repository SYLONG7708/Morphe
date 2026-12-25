import java.util.*;
import com.sylong.bluem.update.ClientPolicy;
public final class ClientPolicyTest {
    private static int checks;
    static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); checks++; }
    public static void main(String[] args) {
        Set<String> available = new HashSet<>(ClientPolicy.ALLOWED);
        Set<String> js = new HashSet<>(Arrays.asList("TV_SABR", "TV_SIMPLY"));
        List<String> legacy = Arrays.asList("TV_SABR", "ANDROID_CREATOR", "TV_SIMPLY");
        List<String> old = ClientPolicy.compatible(legacy, available, js, false);
        check(old.equals(Arrays.asList("VISIONOS_1_02", "ANDROID_CREATOR")), "WebView 87 must never prefer or fallback to JS clients");
        check(ClientPolicy.preferred("VISIONOS_1_02", "VISIONOS_1_02", "").isEmpty(), "managed preference cannot override signed order");
        check(ClientPolicy.preferred("ANDROID_CREATOR", "VISIONOS_1_02", "").equals("ANDROID_CREATOR"), "manual preference retained");
        check(ClientPolicy.preferred("TV_SIMPLY", "TV_SIMPLY", "ANDROID_CREATOR").equals("ANDROID_CREATOR"), "explicit preference survives managed fallback");
        check(ClientPolicy.preferred("VISIONOS_1_02", "", "").isEmpty(), "first launch uses compatible signed defaults");
        Map<String,Long> failures = new HashMap<>();
        check("VISIONOS_1_02".equals(ClientPolicy.choose(old, "TV_SABR", "TV_SIMPLY", failures, 10)), "stale healthy and user defaults cannot override capability");
        check("ANDROID_CREATOR".equals(ClientPolicy.choose(old, "ANDROID_CREATOR", "TV_SIMPLY", failures, 10)), "actual healthy fallback is remembered across cold starts");
        failures.put("ANDROID_CREATOR", 100L);
        check("VISIONOS_1_02".equals(ClientPolicy.choose(old, "ANDROID_CREATOR", "ANDROID_CREATOR", failures, 10)), "failing remembered source cools down");
        check("ANDROID_CREATOR".equals(ClientPolicy.choose(old, "ANDROID_CREATOR", "", failures, 100)), "source becomes eligible after cooldown");
        List<String> modern = ClientPolicy.compatible(legacy, available, js, true);
        check(modern.get(0).equals("TV_SABR") && modern.contains("VISIONOS_1_02"), "modern runtime retains signed order and independent fallback");
        check(ClientPolicy.choose(Collections.emptyList(), "TV_SABR", "TV_SIMPLY", failures, 10)==null, "no compatible runtime fails closed");
        check(!ClientPolicy.reuseAutomaticHistory(false, false, false), "no remembered capability on first install");
        check(!ClientPolicy.reuseAutomaticHistory(false, true, true), "legacy success without runtime proof");
        check(ClientPolicy.reuseAutomaticHistory(true, false, false), "retain working old runtime");
        check(ClientPolicy.reuseAutomaticHistory(true, true, true), "retain working modern runtime");
        check(!ClientPolicy.reuseAutomaticHistory(true, false, true), "discard old evidence after capability gain");
        check(!ClientPolicy.reuseAutomaticHistory(true, true, false), "discard modern evidence after capability loss");
        String stale = ClientPolicy.reuseAutomaticHistory(true, false, true) ? "VISIONOS_1_02" : "";
        check("TV_SABR".equals(ClientPolicy.choose(modern, "", stale, failures, 200)), "upgrade rechecks signed default");
        check("ANDROID_CREATOR".equals(ClientPolicy.choose(modern, "ANDROID_CREATOR", stale, failures, 200)), "manual selection survives migration");
        check("TV_SABR".equals(ClientPolicy.choose(modern, "ANDROID_CREATOR", stale, failures, 10)), "upgrade respects existing cooldowns");
        check("ANDROID_CREATOR".equals(ClientPolicy.choose(modern, "", "ANDROID_CREATOR", failures, 200)), "verified fallback survives normal relaunch");
        check("VISIONOS_1_02".equals(ClientPolicy.choose(old, "TV_SABR", "TV_SIMPLY", failures, 200)), "downgrade filters both incompatible preferences");
        available.remove("VISIONOS_1_02");
        check(ClientPolicy.compatible(legacy, available, js, false).equals(Arrays.asList("ANDROID_CREATOR")), "removed upstream enums are never selected");
        check(!ClientPolicy.compatible(Arrays.asList("UNTRUSTED", "TV_SABR", "TV_SABR"), available, js, true).contains("UNTRUSTED"), "untrusted client rejected");
        System.out.println("ClientPolicyTest: " + checks + " checks PASS");
    }
}
