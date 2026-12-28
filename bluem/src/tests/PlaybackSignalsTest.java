import com.sylong.bluem.update.PlaybackSignals;
import com.sylong.bluem.update.PlaybackSignals.Failure;
public final class PlaybackSignalsTest {
    static int checks;
    static void check(boolean ok,String message){if(!ok)throw new AssertionError(message); checks++;}
    public static void main(String[] args) {
        check(PlaybackSignals.watchActivity("com.google.android.apps.youtube.app.watchwhile.InternalMainActivity"),"internal playback page remains watched");
        check(!PlaybackSignals.watchActivity("com.google.android.apps.youtube.app.settings.SettingsActivity"),"settings page excluded");
        check(PlaybackSignals.failure(true,"播放時發生問題\n(播放 ID：example)\n輕觸以重試",false)==Failure.TRANSIENT,"real Chinese error without state hook");
        check(PlaybackSignals.failure(false,"播放時發生問題",false)==Failure.NONE,"hidden stale error is ignored");
        check(PlaybackSignals.failure(false,"",true)==Failure.TRANSIENT,"media session error without visible overlay");
        check(PlaybackSignals.failure(true,"No internet connection",false)==Failure.NETWORK,"network classification");
        check(PlaybackSignals.failure(true,"請登入以確認你不是機器人",true)==Failure.ACCOUNT,"login is not an automatic retry loop");
        check(PlaybackSignals.failure(true,"This video is private",true)==Failure.CONTENT,"private content is not retried");
        check(PlaybackSignals.failure(true,"影片已移除",true)==Failure.CONTENT,"removed video is not retried");
        check(PlaybackSignals.failure(true,"Video unavailable",false)==Failure.TRANSIENT,"generic unavailable may be transient");
        check(!PlaybackSignals.paused("PAUSED",2,true),"visible error overrides stale paused enum");
        check(PlaybackSignals.paused("PLAYING",2,false),"actual media pause beats stale enum");
        check(!PlaybackSignals.paused("PAUSED",3,false),"actual playback beats stale enum");
        check(PlaybackSignals.resumePosition(0,2267000,true)==2267000,"preserve last healthy long-video position");
        check(PlaybackSignals.resumePosition(0,2267000,false)==0,"intentional seek to beginning preserved");
        check(PlaybackSignals.resumePosition(-1,2267000,true)==2267000,"missing controller position preserved");
        check(!PlaybackSignals.stateError("UNRECOVERABLE_ERROR",7,true),"progress defeats an obsolete media notification error");
        check(PlaybackSignals.stateError("PLAYING",7,false),"actual media error defeats stale enum");
        check(!PlaybackSignals.activePlayback(false,false,false,true,false,true,false,true),"exhausted buffering can receive a repair update after idle grace");
        check(PlaybackSignals.activePlayback(false,true,false,true,false,true,false,true),"resumed playback still blocks installation");
        check(!PlaybackSignals.activePlayback(true,false,false,false,false,false,false,true),"paused player can update after idle grace");
        check(PlaybackSignals.failure(true,"無法連接伺服器，請稍後再試",false)==Failure.NETWORK,"traditional Chinese server connection failure");
        check(PlaybackSignals.failure(true,"Connection timed out",false)==Failure.NETWORK,"server timeout classification");
        check(PlaybackSignals.failure(true,"Server error: sign in to verify your age",true)==Failure.ACCOUNT,"account restrictions take priority over server wording");
        check(!PlaybackSignals.progressing(-1,0),"uninitialized zero is not healthy playback");
        check(!PlaybackSignals.progressing(0,10000),"seeking is not confirmed playback");
        check(PlaybackSignals.progressing(15000,16000),"sustained position advancement is playback");
        check(!PlaybackSignals.playerOpen("jNQXAC9IVRw","NONE","null",-1),"home feed prefetch must not block installation");
        check(!PlaybackSignals.playerOpen("jNQXAC9IVRw","WATCH_WHILE_DISMISSED","null",-1),"dismissed stale video does not block");
        check(PlaybackSignals.playerOpen("jNQXAC9IVRw","WATCH_WHILE_MAXIMIZED","null",-1),"real player with missing state remains protected");
        check(PlaybackSignals.playerOpen("jNQXAC9IVRw","NONE","null",3),"background audio remains protected");
        check(PlaybackSignals.playerOpen("jNQXAC9IVRw","SHORTS","PLAYING",-1),"Shorts playback remains protected");
        check(!PlaybackSignals.playerOpen("bad","NONE","null",-1),"invalid prefetch ID is not playback");
        check(!PlaybackSignals.safeRuntimeChange(true,null,"null",-1,false,false),"missing player type is not verified idle");
        for (int media : new int[]{3,4,5,6,8,9,10,11}) {
            check(PlaybackSignals.liveTransport(media,false),"live session must protect update gate " + media);
            check(!PlaybackSignals.safeRuntimeChange(true,"NONE","null",media,false,false),"hidden session protects runtime " + media);
        }
        for (int media : new int[]{-1,0,1,2,7})
            check(!PlaybackSignals.liveTransport(media,false),"inactive session " + media);
        check(PlaybackSignals.liveTransport(3,true),"playing beats earlier failed recovery");
        check(!PlaybackSignals.liveTransport(6,true),"exhausted buffering can get an idle repair");
        check(PlaybackSignals.safeRuntimeChange(true,"NONE","null",-1,false,false),"fresh home adopts verified WebView result");
        check(PlaybackSignals.safeRuntimeChange(true,"WATCH_WHILE_DISMISSED","ENDED",1,false,false),"dismissed player permits re-evaluation");
        check(!PlaybackSignals.safeRuntimeChange(false,"NONE","null",-1,false,false),"never change runtime from background");
        check(!PlaybackSignals.safeRuntimeChange(true,"WATCH_WHILE_FULLSCREEN","null",-1,false,false),"foreground video remains intact");
        check(!PlaybackSignals.safeRuntimeChange(true,"SHORTS","null",-1,false,false),"short player remains intact");
        check(!PlaybackSignals.safeRuntimeChange(true,"NONE","PLAYING",-1,false,false),"unreported background audio remains protected");
        check(!PlaybackSignals.safeRuntimeChange(true,"NONE","null",2,false,false),"do not interrupt a paused session");
        check(!PlaybackSignals.safeRuntimeChange(true,"NONE","null",-1,true,false),"grace period respected");
        check(!PlaybackSignals.safeRuntimeChange(true,"NONE","null",-1,false,true),"advancing playhead beats stale home UI");
        for (String state : new String[]{"NEW","PLAYING","null"}) {
            check(PlaybackSignals.localConnecting(true,true,state,8,false,false,false), "local connection " + state);
            check(!PlaybackSignals.localConnecting(false,true,state,8,false,false,false), "background, feed or Shorts");
            check(!PlaybackSignals.localConnecting(true,false,state,8,false,false,false), "cast or unknown route");
            check(!PlaybackSignals.localConnecting(true,true,state,8,true,false,false), "progress");
            check(!PlaybackSignals.localConnecting(true,true,state,8,false,true,false), "manual pause");
            check(!PlaybackSignals.localConnecting(true,true,state,8,false,false,true), "blocked content");
        }
        for (int code : new int[]{-1,0,1,2,3,4,5,6,7,9,10,11})
            check(!PlaybackSignals.localConnecting(true,true,"NEW",code,false,false,false), "no inferred connection " + code);
        for (String state : new String[]{"PAUSED","ENDED","RECOVERABLE_ERROR","UNRECOVERABLE_ERROR","BUFFERING","unknown"})
            check(!PlaybackSignals.localConnecting(true,true,state,8,false,false,false), "noneligible state " + state);
        System.out.println("PlaybackSignalsTest: " + checks + " lifecycle/error/media/position/update-idle regressions PASS");
    }
}
