import com.sylong.bluem.update.DeviceChannel;
import org.json.*;
public class DeviceChannelTest {
 static int n;
 static void ok(boolean v){if(!v)throw new AssertionError("channel case "+n);n++;}
 public static void main(String[]args)throws Exception {
   for(String id:new String[]{"GT6-CAR","QCOM-665-GT6H-EAU-T16.00","ksw trinket","GT6H"}) ok("gt6".equals(DeviceChannel.detect(id).group));
   for(String id:new String[]{"7870","7865","7862","9863","825"}) ok(id.equals(DeviceChannel.detect("uis"+id+"sc").model));
   for(String id:new String[]{"QCOM 665", "SM6125", "GT60","unknown","ums512_1h10_Natv"})ok("general".equals(DeviceChannel.detect(id).group));
   var u=DeviceChannel.detect("ums512_1h10_Natv");
   var m=new JSONObject("{delivery:{schema:1,group:general,paused:false,hold_models:[\"7862\"]}}");
   ok(u.held(m));ok(!DeviceChannel.detect("uis7870sc").held(m));
   ok(u.url("https://x/blue-m-stable.json").equals("https://x/blue-m-general.json"));
   try{DeviceChannel.detect("gt6-car").held(m);throw new AssertionError();}catch(Exception expected){n++;}
   m.getJSONObject("delivery").put("paused",true);ok(DeviceChannel.detect("uis7870sc").held(m));
   for(int i=0;i<16;i++)ok(DeviceChannel.serviceFirst((i&1)>0,(i&2)>0,(i&4)>0,(i&8)>0)==(i!=7));
   System.out.println("DeviceChannelTest "+n+" checks PASS");
 }
}
