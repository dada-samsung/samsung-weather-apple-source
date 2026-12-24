import android.content.*;
import android.graphics.*;
import android.hardware.display.*;
import android.media.*;
import android.os.*;
import java.io.*;
import java.nio.ByteBuffer;
/** Trusted virtual display holder for background Hello Weather refresh
 *  and invisible UI testing. Root app_process only: creates an invisible
 *  virtual display, prints VDISP_ID=<id>, holds it N seconds, saves
 *  latest frame to /data/local/tmp/vdisp-frame.jpg every 2s (screencap
 *  cannot capture virtual displays). Verified 2026-12-24. */
public class VDisp {
  public static void main(String[] a) throws Exception {
    Looper.prepareMainLooper();
    Class<?> at = Class.forName("android.app.ActivityThread");
    Object thread = at.getMethod("systemMain").invoke(null);
    Context ctx = (Context) at.getMethod("getSystemContext").invoke(thread);
    DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
    final ImageReader ir = ImageReader.newInstance(1080, 1920, PixelFormat.RGBA_8888, 3);
    int flags = 1|2|8|64|128|256|1024|2048|4096;
    VirtualDisplay vd = dm.createVirtualDisplay("dada-weather-refresh", 1080, 1920, 420, ir.getSurface(), flags);
    System.out.println("VDISP_ID=" + vd.getDisplay().getDisplayId());
    System.out.flush();
    Thread saver = new Thread(() -> {
      while (true) {
        try {
          Thread.sleep(2000);
          Image img = ir.acquireLatestImage();
          if (img == null) continue;
          Image.Plane plane = img.getPlanes()[0];
          ByteBuffer buf = plane.getBuffer();
          int rowStride = plane.getRowStride();
          int pixelStride = plane.getPixelStride();
          Bitmap bmp = Bitmap.createBitmap(rowStride / pixelStride, 1920, Bitmap.Config.ARGB_8888);
          bmp.copyPixelsFromBuffer(buf);
          img.close();
          Bitmap cropped = Bitmap.createScaledBitmap(Bitmap.createBitmap(bmp, 0, 0, 1080, 1920), 540, 960, true);
          File tmp = new File("/data/local/tmp/.vdisp-frame.tmp.jpg");
          FileOutputStream out = new FileOutputStream(tmp);
          cropped.compress(Bitmap.CompressFormat.JPEG, 82, out);
          out.close();
          tmp.renameTo(new File("/data/local/tmp/vdisp-frame.jpg"));
        } catch (Throwable ignored) {}
      }
    });
    saver.setDaemon(true);
    saver.start();
    Thread.sleep((a.length > 1 ? Long.parseLong(a[1]) : 50) * 1000);
    vd.release();
    System.out.println("VDISP_RELEASED");
  }
}
