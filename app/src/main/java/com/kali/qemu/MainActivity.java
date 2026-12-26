package com.kali.qemu;

import android.app.PendingIntent;
import android.content.*;
import android.hardware.usb.*;
import android.os.*;
import android.provider.Settings;
import android.net.Uri;
import android.widget.*;
import androidx.appcompat.app.AppCompatActivity;
import java.io.*;
import java.util.*;

public class MainActivity extends AppCompatActivity {
    private static final String ACTION_USB_PERMISSION = "com.kali.qemu.USB_PERMISSION";
    private TextView tvConsole;
    private EditText etCmd;
    private ScrollView scrollView;
    private java.lang.Process qemuProcess;
    private OutputStream processInput;
    private UsbManager usbManager;

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        public void onReceive(Context context, Intent intent) {
            if (ACTION_USB_PERMISSION.equals(intent.getAction())) {
                UsbDevice device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) && device != null) {
                    UsbDeviceConnection conn = usbManager.openDevice(device);
                    int fd = (conn != null) ? conn.getFileDescriptor() : -1;
                    log("USB OTG Connected! FD=" + fd);
                    launchQemu(fd);
                } else {
                    log("USB Permission Denied. Starting without OTG...");
                    launchQemu(-1);
                }
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        tvConsole = findViewById(R.id.tvConsole);
        etCmd = findViewById(R.id.etCmd);
        scrollView = findViewById(R.id.scrollView);
        usbManager = (UsbManager) getSystemService(Context.USB_SERVICE);

        registerReceiver(usbReceiver, new IntentFilter(ACTION_USB_PERMISSION), Context.RECEIVER_NOT_EXPORTED);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
            startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:" + getPackageName())));
        }

        findViewById(R.id.btnStart).setOnClickListener(v -> checkUsbAndStart());
        findViewById(R.id.btnStop).setOnClickListener(v -> {
            if (qemuProcess != null) qemuProcess.destroyForcibly();
            log("VM Stopped.");
        });
        findViewById(R.id.btnSend).setOnClickListener(v -> {
            String cmd = etCmd.getText().toString() + "\n";
            etCmd.setText("");
            new Thread(() -> {
                try {
                    if (processInput != null) {
                        processInput.write(cmd.getBytes());
                        processInput.flush();
                    }
                } catch (Exception e) { log("Error: " + e.getMessage()); }
            }).start();
        });
    }

    private void checkUsbAndStart() {
        HashMap<String, UsbDevice> deviceList = usbManager.getDeviceList();
        if (!deviceList.isEmpty()) {
            UsbDevice device = deviceList.values().iterator().next();
            log("USB Device Found: " + device.getProductName());
            PendingIntent pi = PendingIntent.getBroadcast(this, 0, new Intent(ACTION_USB_PERMISSION), PendingIntent.FLAG_MUTABLE);
            usbManager.requestPermission(device, pi);
        } else {
            log("Starting Kali in Turbo Mode...");
            launchQemu(-1);
        }
    }

    private String resolveFastImage(String fileName) {
        File internalFile = new File(getFilesDir(), fileName);
        File sdcardFile = new File("/sdcard/Download/" + fileName);
        if (internalFile.exists()) return internalFile.getAbsolutePath();
        if (sdcardFile.exists()) {
            log("Copying " + fileName + " to fast internal storage (1-time)...");
            try (InputStream in = new FileInputStream(sdcardFile);
                 OutputStream out = new FileOutputStream(internalFile)) {
                byte[] buf = new byte[1024 * 1024];
                int len;
                while ((len = in.read(buf)) > 0) out.write(buf, 0, len);
                log("Copy complete! Running from fast storage.");
                return internalFile.getAbsolutePath();
            } catch (Exception e) {
                return sdcardFile.getAbsolutePath();
            }
        }
        return null;
    }

    private void launchQemu(int usbFd) {
        new Thread(() -> {
            try {
                String armImg = resolveFastImage("kali.img");
                String x86Img = (armImg == null) ? resolveFastImage("kali-x86.img") : null;
                List<String> cmd = new ArrayList<>();

                if (armImg != null) {
                    log("Mode: Native ARM64 (5x Super Fast)");
                    cmd.addAll(Arrays.asList(
                        "/data/data/com.termux/files/usr/bin/qemu-system-aarch64",
                        "-machine", "virt,accel=tcg,thread=multi",
                        "-cpu", "cortex-a55",
                        "-m", "2048", "-smp", "4",
                        "-bios", "/data/data/com.termux/files/usr/share/qemu/edk2-aarch64-code.fd",
                        "-drive", "file=" + armImg + ",format=raw,if=virtio,cache=unsafe,aio=threads",
                        "-device", "qemu-xhci",
                        "-netdev", "user,id=net0", "-device", "virtio-net-pci,netdev=net0",
                        "-nographic"
                    ));
                } else if (x86Img != null) {
                    log("Mode: x86_64 Turbo TCG");
                    cmd.addAll(Arrays.asList(
                        "/data/data/com.termux/files/usr/bin/qemu-system-x86_64",
                        "-machine", "q35,accel=tcg,thread=multi",
                        "-cpu", "qemu64",
                        "-m", "2048", "-smp", "4",
                        "-drive", "file=" + x86Img + ",format=raw,if=virtio,cache=unsafe,aio=threads",
                        "-device", "qemu-xhci",
                        "-netdev", "user,id=net0", "-device", "virtio-net-pci,netdev=net0",
                        "-nographic"
                    ));
                } else {
                    log("Error: Put kali.img (ARM64) or kali-x86.img in /sdcard/Download/");
                    return;
                }

                if (usbFd > 0) {
                    cmd.add("-device");
                    cmd.add("usb-host,hostfd=" + usbFd);
                }

                ProcessBuilder pb = new ProcessBuilder(cmd);
                pb.environment().put("LD_LIBRARY_PATH", "/data/data/com.termux/files/usr/lib");
                pb.redirectErrorStream(true);
                qemuProcess = pb.start();
                processInput = qemuProcess.getOutputStream();

                BufferedReader reader = new BufferedReader(new InputStreamReader(qemuProcess.getInputStream()));
                String line;
                while ((line = reader.readLine()) != null) {
                    log(line);
                }
            } catch (Exception e) {
                log("Launch Failed: " + e.getMessage());
            }
        }).start();
    }

    private void log(String msg) {
        runOnUiThread(() -> {
            tvConsole.append("\n" + msg);
            scrollView.fullScroll(ScrollView.FOCUS_DOWN);
        });
    }
}
