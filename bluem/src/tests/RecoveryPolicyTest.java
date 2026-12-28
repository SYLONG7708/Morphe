import com.sylong.bluem.update.RecoveryPolicy;
public final class RecoveryPolicyTest {
    static void expect(boolean ok, String what) { if (!ok) throw new AssertionError(what); }
    static RecoveryPolicy.Action s(RecoveryPolicy p, long now, long pos, boolean online, boolean paused, boolean loading) {
        return p.sample(now, "same-video", pos, true, online, paused, loading, false, 6000);
    }
    public static void main(String[] args) {
        RecoveryPolicy p = new RecoveryPolicy();
        s(p, 0, 59000, true, false, true);
        s(p, 6000, 59000, true, false, true);
        expect(s(p, 7999, 59000, true, false, true) == RecoveryPolicy.Action.NONE, "startup grace");
        expect(s(p, 8000, 59000, true, false, true) == RecoveryPolicy.Action.REFRESH, "refresh before changing source");
        expect(s(p, 15000, 59000, true, false, true) == RecoveryPolicy.Action.NONE, "reload grace");
        p.sample(15500,"",-1,false,true,false,false,false,6000);
        s(p, 16000, 59000, true, false, true);
        expect(s(p, 22000, 59000, true, false, true) == RecoveryPolicy.Action.SWITCH, "same video after empty reload state");
        expect(s(p, 30000, 59000, true, false, true) == RecoveryPolicy.Action.SWITCH, "second source fallback");
        expect(s(p, 38000, 59000, true, false, true) == RecoveryPolicy.Action.EXHAUSTED, "bounded retries");
        expect(s(p, 50000, 59000, true, false, true) == RecoveryPolicy.Action.NONE, "backoff after failed episode");
        for (boolean offline : new boolean[]{true, false}) {
            p = new RecoveryPolicy();
            for (int t=0;t<120000;t+=1000)
                expect(s(p,t,59000,!offline,!offline,true)==RecoveryPolicy.Action.NONE,"offline or paused");
        }
        p = new RecoveryPolicy();
        for (int t=0;t<120000;t+=1000)
            expect(s(p,t,t,true,false,false)==RecoveryPolicy.Action.NONE,"normal playback");
        p = new RecoveryPolicy(); s(p,0,59000,true,false,true); s(p,6000,59000,true,false,true);
        expect(s(p,12000,180000,true,false,true)==RecoveryPolicy.Action.NONE,"seek resets stall");
        expect(s(p,16000,180000,true,false,true)==RecoveryPolicy.Action.NONE,"seek grace");
        p = new RecoveryPolicy();
        for(int t=0;t<30000;t+=1000)
            expect(p.sample(t,"same",0,false,true,false,true,false,6000)==RecoveryPolicy.Action.NONE,"no active player");
        p = new RecoveryPolicy();
        expect(error(p,0,2267000,true)==RecoveryPolicy.Action.NONE,"explicit error debounce");
        expect(error(p,2000,0,true)==RecoveryPolicy.Action.REFRESH,"error at 37:47 cannot be hidden by position reset");
        expect(error(p,10000,0,true)==RecoveryPolicy.Action.SWITCH,"error first fallback");
        expect(error(p,18000,0,true)==RecoveryPolicy.Action.SWITCH,"error second fallback");
        expect(error(p,26000,0,true)==RecoveryPolicy.Action.EXHAUSTED,"error retry ceiling");
        expect(error(p,85000,0,true)==RecoveryPolicy.Action.NONE,"error cooldown");
        error(p,86000,0,true);
        expect(error(p,88000,0,true)==RecoveryPolicy.Action.REFRESH,"recover after cooldown without relaunch");
        error(p,96000,0,true); error(p,104000,0,true);
        expect(error(p,112000,0,true)==RecoveryPolicy.Action.EXHAUSTED,"rolling six per ten minutes");
        expect(error(p,120000,0,false)==RecoveryPolicy.Action.NONE,"offline no reload");
        error(p,122000,0,true);
        expect(error(p,124000,0,true)==RecoveryPolicy.Action.EXHAUSTED,"network flaps do not reset global budget");
        p = new RecoveryPolicy(); error(p,0,0,true); error(p,2000,0,true);
        for(int t=3000;t<=98000;t+=1000)s(p,t,t,true,false,false);
        expect(p.attempts()==0,"long healthy playback opens a new recovery episode");
        // Preserve the same id across the healthy and subsequent failing portions.
        p.sample(100000,"same-video",98000,true,true,false,false,true,6000);
        expect(p.sample(102000,"same-video",98000,true,true,false,false,true,6000)==RecoveryPolicy.Action.REFRESH,
            "later error on a long video can recover again");
        p = new RecoveryPolicy();error(p,0,0,false);error(p,100000,0,false);
        expect(error(p,101000,0,true)==RecoveryPolicy.Action.NONE,"network return debounce");
        expect(error(p,103000,0,true)==RecoveryPolicy.Action.REFRESH,"network return resumes pending playback");
        // UIS7870 bench trace, 59.993 s position with intermittent PLAYING and BUFFERING.
        p = new RecoveryPolicy();
        for (int t=0; t<60000; t+=1000) s(p,t,t,true,false,false);
        long[] sampleMs = {0,2400,4900,7300,9700,12200,14600,17100,19500,21900,24400,26900,29500};
        int[] media = {3,6,6,3,3,3,3,3,6,3,3,3,3};
        long firstRecovery = -1;
        for (int i=0; i<sampleMs.length; i++) {
            RecoveryPolicy.Action action = s(p,60000+sampleMs[i],59993,true,false,media[i]==6);
            if (action != RecoveryPolicy.Action.NONE) { firstRecovery = sampleMs[i]; break; }
        }
        expect(firstRecovery==9700, "repeated PLAYING with no movement cannot hide buffering");
        for (int stop=0;stop<6;stop++) {
            p=new RecoveryPolicy();
            for (int t=0;t<=20000;t+=1000) s(p,t,t,true,false,false);
            s(p,21000,20000,true,false,true);
            long newPosition = stop==0 ? 20300 : stop==1 ? 10000 : 20000;
            p.sample(22000,stop==2?"other":"same-video",newPosition,stop!=3,stop!=4,stop==5,false,false,6000);
            for (int t=23000;t<=45000;t+=1000)
                expect(p.sample(t,stop==2?"other":"same-video",newPosition,true,true,false,false,false,6000)
                    ==RecoveryPolicy.Action.NONE,"advance/seek/new video/ineligible/offline/pause must clear buffering");
        }
        System.out.println("UIS7870 frozen-position trace and six interruption cases PASS");
        for (int scenario=0;scenario<11;scenario++) {
            p = new RecoveryPolicy(); int actual = 0;
            for (int sec = 0;sec<=62;sec++) {
                if(scenario==9 && sec>=18 && sec<=21)continue;
                boolean before=sec<18, focus=scenario!=1 || before;
                boolean on=scenario!=2 || before, paused=scenario==3 && !before;
                boolean enabled=focus && (scenario!=5 || before) && (scenario!=10 || sec!=18);
                long pos=scenario==4 ? sec*1000 : scenario==6 && !before ? 10000 : 0;
                String id=scenario==7 && !before ? "next" : "watch";
                RecoveryPolicy.Action act=p.sample(sec*1000L,id,pos,scenario!=8 || before,
                    on,paused,false,false,6000,enabled);
                if (act!=RecoveryPolicy.Action.NONE) {
                    actual++;
                    int min=scenario==9?42:scenario==10?39:scenario==6?39:scenario==7?38:20;
                    expect(sec==min+(actual-1)*21,"restart grace on interrupted connection " + scenario + " " + sec);
                    expect(act==(actual==1?RecoveryPolicy.Action.REFRESH:RecoveryPolicy.Action.SWITCH),
                        "bounded existing slot order " + scenario);
                }
            }
            int target=scenario==0 ? 3 : scenario==6 || scenario==7 || scenario==10 ? 2 : scenario==9 ? 1 : 0;
            expect(actual==target,"unexpected connection actions " + scenario + ": "+actual);
        }
        System.out.println("Connection watchdog: 11 continuous/paused/focus/offline/seek/switch/sample-gap traces PASS");
        System.out.println("RecoveryPolicyTest: buffering, explicit error, vanished position, long-video recovery, network return, backoff, rolling limit PASS");
    }
    static RecoveryPolicy.Action error(RecoveryPolicy p,long now,long position,boolean online) {
        return p.sample(now,"same-video",position,true,online,false,false,true,6000);
    }
}
