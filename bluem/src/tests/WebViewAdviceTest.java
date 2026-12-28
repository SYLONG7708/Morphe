import com.sylong.bluem.update.WebViewAdvice;
import com.sylong.bluem.update.WebViewAdvice.State;
import com.sylong.bluem.update.WebViewAdvice.Route;
public final class WebViewAdviceTest {
    static int checks;
    static void expect(boolean v) {
        if (!v) throw new AssertionError("WebView case " + (checks+1));
        checks++;
    }
    public static void main(String[] args) {
        expect(WebViewAdvice.result(false,false,false,false)==State.UNKNOWN);
        expect(WebViewAdvice.result(true,false,false,false)==State.LIMITED);
        expect(WebViewAdvice.result(true,true,false,false)==State.CHECKING);
        expect(WebViewAdvice.result(true,true,true,false)==State.LIMITED);
        expect(WebViewAdvice.result(true,true,true,true)==State.READY);
        expect(WebViewAdvice.result(true,false,true,true)==State.LIMITED);
        String pkg="com.google.android.webview", id=pkg+"/428010133";
        for (State state:State.values()) {
            for (boolean allowed:new boolean[]{true,false}) for(boolean playing:new boolean[]{false,true}) {
                boolean limited=state==State.LIMITED && allowed && !playing;
                expect(WebViewAdvice.suggest(state,allowed,playing)==limited);
                expect(WebViewAdvice.route(state,allowed,playing,id,id,pkg)==(limited?Route.PLAY:Route.NONE));
                expect(WebViewAdvice.route(state,allowed,playing,id,pkg+"/819506001",pkg)==Route.NONE);
            }
        }
        for (String unknown: new String[]{"com.android.webview","com.vendor.engine",
                "com.google.android.webview.beta","com.android.chrome.beta","com.google.android.webview.other"}) {
            String cur=unknown+"/214";
            expect(WebViewAdvice.route(State.LIMITED,true,false,cur,cur,unknown)==Route.SYSTEM);
        }
        expect(WebViewAdvice.route(State.LIMITED,true,false,"a","a",pkg)==Route.NONE);
        expect(WebViewAdvice.route(State.LIMITED,true,false,null,null,pkg)==Route.NONE);
        expect(WebViewAdvice.route(State.LIMITED,true,false,"","",pkg)==Route.NONE);
        expect(WebViewAdvice.route(State.LIMITED,true,false,id,id,null)==Route.NONE);
        expect(WebViewAdvice.route(State.LIMITED,true,false,"com.android.chrome/13",
                "com.android.chrome/13","com.android.chrome")==Route.PLAY);
        System.out.println("WebViewAdviceTest passed: "+checks+" checks");
    }
}
