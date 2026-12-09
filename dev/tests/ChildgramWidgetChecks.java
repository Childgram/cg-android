package org.telegram.utils.twidget;

import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.os.Binder;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;

import org.telegram.messenger.AppGlobalConfig;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ChildgramAccess;
import org.telegram.messenger.ChildgramParentalSettings;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_bots;
import org.telegram.ui.BotProfileWidgetActivity;
import org.telegram.ui.Components.WidgetInlinePreview;
import org.telegram.utils.server.config.ConfigBoolean;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.DeflaterOutputStream;

/** Synthetic, offline widgets only. Called by the parental suite, which restores its preferences. */
public final class ChildgramWidgetChecks {
    private static final String HTML = "<html><body style='margin:0'><div id='box'>Childgram widget check</div><script>"
            + "var n=0;function resize(){document.getElementById('box').style.height=(++n%2?160:240)+'px';}"
            + "resize();setInterval(resize,200);</script></body></html>";
    private int assertions;

    public static int run(Instrumentation instrumentation) throws Exception {
        ChildgramWidgetChecks checks = new ChildgramWidgetChecks();
        checks.check(instrumentation);
        return checks.assertions;
    }

    private void check(Instrumentation instrumentation) throws Exception {
        WidgetSandboxSession[] normal = new WidgetSandboxSession[1];
        WidgetSandboxSession[] previewSession = new WidgetSandboxSession[1];
        WidgetInlinePreview[] preview = new WidgetInlinePreview[1];
        WidgetSandboxMessage[] profile = new WidgetSandboxMessage[1];
        AtomicBoolean profileDisabled = new AtomicBoolean();
        ConfigBoolean[] serverFlags = new ConfigBoolean[UserConfig.MAX_ACCOUNT_COUNT];
        boolean[] originalFlags = new boolean[serverFlags.length];
        boolean originalIsolated = WidgetEngine.isolated;
        String[] previewUrl = new String[1];
        Field configValue = field(AppGlobalConfig.getInstance(0).widgetsDisabled.getClass(), "value");
        try {
            // Override only in-memory server flags; never send or persist account configuration.
            for (int account = 0; account < serverFlags.length; account++) {
                serverFlags[account] = AppGlobalConfig.getInstance(account).widgetsDisabled;
                originalFlags[account] = serverFlags[account].get();
                configValue.setBoolean(serverFlags[account], false);
            }
            WidgetEngine.isolated = true;
            expect("native widgets are disabled by parental default", WidgetSandboxSession.disabledByConfig());
            boolean keptBefore = field(WidgetRemoteEngine.class, "kept").getBoolean(WidgetRemoteEngine.INSTANCE);
            WidgetSandboxSession.prewarmEngine(instrumentation.getTargetContext());
            WidgetSandboxSession.expectSession();
            expect("parental default does not bind any widget engine", firstProcess(WidgetRemoteEngine.INSTANCE) == null);
            expect("parental default does not retain a prewarmed engine",
                    field(WidgetRemoteEngine.class, "kept").getBoolean(WidgetRemoteEngine.INSTANCE) == keptBefore);
            normal[0] = new WidgetSandboxSession(instrumentation.getTargetContext(), HTML, false, 1);
            boolean rejected = false;
            try { normal[0].start(320, false); }
            catch (IllegalStateException expected) { rejected = true; }
            expect("default restriction rejects native startup", rejected);
            expect("blocked startup has no engine handle", sessionHandle(normal[0]) == 0);
            expect("blocked startup produced no frame", normal[0].dump() == null);
            instrumentation.runOnMainSync(normal[0]::close);
            checkPendingStartup(instrumentation);

            TLRPC.TL_botInlineResult result = new TLRPC.TL_botInlineResult();
            result.id = "childgram-local-widget-check";
            result.query_id = -System.nanoTime();
            TLRPC.TL_botInlineMessageWidget widget = new TLRPC.TL_botInlineMessageWidget();
            widget.width = 200;
            widget.height = 100;
            ByteArrayOutputStream compressed = new ByteArrayOutputStream();
            try (DeflaterOutputStream deflater = new DeflaterOutputStream(compressed)) {
                deflater.write(HTML.getBytes(StandardCharsets.UTF_8));
            }
            widget.payload = compressed.toByteArray();
            TL_bots.TL_botProfileWidget profileWidget = new TL_bots.TL_botProfileWidget();
            profileWidget.payload = widget.payload;
            long botId = 9_000_000_000_001L;
            int profileAccount = UserConfig.selectedAccount;
            AtomicBoolean profileAllowed = new AtomicBoolean();
            instrumentation.runOnMainSync(() -> {
                Bundle args = new Bundle();
                args.putLong("user_id", botId);
                profileAllowed.set(ChildgramAccess.getInstance(profileAccount).isFragmentAllowed(new BotProfileWidgetActivity(args)));
                profile[0] = WidgetMedia.profileWidget(profileAccount, botId, profileWidget);
            });
            expect("unknown bot widget profile requires bot access", !profileAllowed.get());
            expect("blocked profile widget creates no runtime", profile[0] == null);
            result.send_message = widget;
            int previewWidth = AndroidUtilities.dp(320);
            instrumentation.runOnMainSync(() -> {
                previewUrl[0] = WidgetMedia.previewUrl(UserConfig.selectedAccount, result);
                preview[0] = new WidgetInlinePreview(new View(instrumentation.getTargetContext()), UserConfig.selectedAccount, result, null);
                preview[0].show(previewWidth);
                WidgetMedia.measure(previewUrl[0], previewWidth, false);
            });
            instrumentation.waitForIdleSync();
            Bitmap[] rendered = new Bitmap[1];
            instrumentation.runOnMainSync(() -> {
                rendered[0] = Bitmap.createBitmap(previewWidth, preview[0].heightPx(previewWidth), Bitmap.Config.ARGB_8888);
                preview[0].draw(new Canvas(rendered[0]), 0, 0);
            });
            try (FileOutputStream image = new FileOutputStream(new File(instrumentation.getTargetContext().getCacheDir(), "childgram-widget-blocked.png"))) {
                expect("blocked preview screenshot saved", rendered[0].compress(Bitmap.CompressFormat.PNG, 100, image));
            } finally {
                rendered[0].recycle();
            }
            expect("blocked inline preview has no runtime", WidgetMedia.find(previewUrl[0]) == null);
            expect("blocked inline preview creates no session", field(WidgetInlinePreview.class, "message").get(preview[0]) == null);
            expect("blocking preserves preview metadata", WidgetMedia.isPreview(previewUrl[0]));

            expect("install native-widget PIN fixture", ChildgramParentalSettings.setPin("4826"));
            int activeAccount = -1;
            for (int account = 0; account < serverFlags.length; account++) {
                if (UserConfig.getInstance(account).isClientActivated()) { activeAccount = account; break; }
            }
            // Keep the shown preview stopped until both the parent and server allow startup.
            if (activeAccount >= 0) configValue.setBoolean(serverFlags[activeAccount], true);
            instrumentation.runOnMainSync(() -> ChildgramParentalSettings.setBlockWidgets(false));
            expect("parent can disable the local widget restriction", !ChildgramParentalSettings.blockWidgets());
            if (activeAccount >= 0) {
                expect("parental opt-out cannot override server widget kill switch", WidgetSandboxSession.disabledByConfig());
                configValue.setBoolean(serverFlags[activeAccount], false);
                instrumentation.runOnMainSync(WidgetMedia::onParentalSettingsChanged);
            }
            expect("parent can allow native widgets", !WidgetSandboxSession.disabledByConfig());
            instrumentation.runOnMainSync(() -> {
                profile[0] = WidgetMedia.profileWidget(profileAccount, botId, profileWidget);
                WidgetMedia.setPage(profile[0], new WidgetMedia.PageHost() {
                    @Override public View hostView() { return null; }
                    @Override public void restartWidget() {}
                    @Override public void onWidgetsDisabled() { profileDisabled.set(true); }
                });
            });
            expect("allowed profile widget has a runtime", profile[0] != null);
            WidgetSandboxSession.prewarmEngine(instrumentation.getTargetContext());
            WidgetSandboxSession.expectSession();
            normal[0] = new WidgetSandboxSession(instrumentation.getTargetContext(), HTML, false, 1);
            instrumentation.runOnMainSync(() -> normal[0].setVisible(true));
            normal[0].start(320, false);
            expect("allowed native widget executes harmless JavaScript", rendersResize(instrumentation, normal[0]));
            expect("allowed widget uses the remote engine", field(WidgetSandboxSession.class, "engine").get(normal[0]) == WidgetRemoteEngine.INSTANCE);
            long normalHandle = sessionHandle(normal[0]);
            expect("allowed widget owns a remote client handle", normalHandle != 0 && clients(WidgetRemoteEngine.INSTANCE).containsKey(normalHandle));
            Object client = clients(WidgetRemoteEngine.INSTANCE).get(normalHandle);
            Object connected = field(client.getClass(), "process").get(client);
            IWidgetEngine remoteService = (IWidgetEngine) field(connected.getClass(), "engine").get(connected);
            expect("widget service Binder belongs to another process", remoteService != null
                    && remoteService.asBinder().queryLocalInterface("org.telegram.utils.twidget.IWidgetEngine") == null);

            instrumentation.waitForIdleSync();
            WidgetSandboxMessage previewMessage = (WidgetSandboxMessage) field(WidgetInlinePreview.class, "message").get(preview[0]);
            expect("allowing widgets resumes an already shown preview", previewMessage != null);
            previewSession[0] = (WidgetSandboxSession) field(WidgetSandboxMessage.class, "session").get(previewMessage);
            expect("allowed inline preview has a session", previewSession[0] != null);
            expect("allowed inline preview executes harmless JavaScript", rendersResize(instrumentation, previewSession[0]));
            long previewHandle = sessionHandle(previewSession[0]);
            expect("allowed inline preview owns a remote client handle", previewHandle != 0
                    && clients(WidgetRemoteEngine.INSTANCE).containsKey(previewHandle));

            instrumentation.runOnMainSync(() -> ChildgramParentalSettings.setBlockWidgets(true));
            instrumentation.waitForIdleSync();
            expect("enabling restriction closes an existing remote session", normal[0].closed() && sessionHandle(normal[0]) == 0);
            expect("enabling restriction closes the live inline preview", previewSession[0].closed() && sessionHandle(previewSession[0]) == 0);
            expect("closed preview returns to its placeholder", field(WidgetInlinePreview.class, "message").get(preview[0]) == null);
            expect("blocking dismisses the visible widget profile", profileDisabled.get());
            int normalStopped = normal[0].records, previewStopped = previewSession[0].records;
            SystemClock.sleep(600);
            instrumentation.waitForIdleSync();
            expect("blocked normal widget publishes no further frames", normal[0].records == normalStopped);
            expect("blocked preview publishes no further frames", previewSession[0].records == previewStopped);
            long destroyDeadline = SystemClock.elapsedRealtime() + 2000;
            while (firstProcess(WidgetRemoteEngine.INSTANCE) != null && SystemClock.elapsedRealtime() < destroyDeadline) {
                SystemClock.sleep(20);
            }
            Map<?, ?> remoteClients = clients(WidgetRemoteEngine.INSTANCE);
            expect("blocking releases both remote client handles", !remoteClients.containsKey(normalHandle) && !remoteClients.containsKey(previewHandle));
            expect("blocking closes all active and spare engine processes", firstProcess(WidgetRemoteEngine.INSTANCE) == null);
            expect("blocking does not delete preview metadata", WidgetMedia.isPreview(previewUrl[0]));
        } finally {
            try {
                instrumentation.runOnMainSync(() -> {
                    if (preview[0] != null) preview[0].hide();
                    if (profile[0] != null) WidgetMedia.releasePage(profile[0]);
                    if (normal[0] != null) normal[0].close();
                    if (previewSession[0] != null) previewSession[0].close();
                    ChildgramParentalSettings.removePin();
                });
            } finally {
                WidgetEngine.isolated = originalIsolated;
                if (previewUrl[0] != null) ((Map<?, ?>) field(WidgetMedia.class, "entries").get(null)).remove(previewUrl[0]);
                for (int account = 0; account < serverFlags.length; account++) {
                    if (serverFlags[account] != null) configValue.setBoolean(serverFlags[account], originalFlags[account]);
                }
            }
        }
    }

    private static boolean rendersResize(Instrumentation instrumentation, WidgetSandboxSession session) {
        int[] height = new int[1];
        int first = 0;
        long deadline = SystemClock.elapsedRealtime() + 15_000;
        while (SystemClock.elapsedRealtime() < deadline) {
            instrumentation.runOnMainSync(() -> {
                if (session.hasLoadedFrame()) height[0] = session.frame().height;
            });
            if (height[0] > 0) {
                if (first != 0 && height[0] != first) return true;
                first = height[0];
            }
            SystemClock.sleep(30);
        }
        return false;
    }

    private void checkPendingStartup(Instrumentation instrumentation) throws Exception {
        // Exercise the real remote binding wait and policy gate, without starting an OS service or any JS.
        Constructor<WidgetRemoteEngine> constructor = WidgetRemoteEngine.class.getDeclaredConstructor();
        constructor.setAccessible(true);
        WidgetRemoteEngine remote = constructor.newInstance();
        PendingConnectionContext context = new PendingConnectionContext(instrumentation.getTargetContext());
        WidgetSandboxSession pending = new WidgetSandboxSession(context, HTML, false, 1);
        field(WidgetSandboxSession.class, "engine").set(pending, remote);
        AtomicReference<Throwable> failure = new AtomicReference<>(), toggleFailure = new AtomicReference<>();
        CountDownLatch finished = new CountDownLatch(1), blocked = new CountDownLatch(1);
        Thread starter = new Thread(() -> {
            try { pending.start(320, false); }
            catch (Throwable error) { failure.set(error); }
            finally { finished.countDown(); }
        }, "childgram-pending-widget-check");
        starter.setDaemon(true);
        try {
            expect("install pending-widget PIN fixture", ChildgramParentalSettings.setPin("4826"));
            instrumentation.runOnMainSync(() -> ChildgramParentalSettings.setBlockWidgets(false));
            starter.start();
            expect("pending startup requests a binding", context.bound.await(2, TimeUnit.SECONDS));
            Object binding = firstProcess(remote);
            expect("startup waits for the withheld service callback", binding != null
                    && field(binding.getClass(), "engine").get(binding) == null && finished.getCount() == 1);
            AndroidUtilities.runOnUIThread(() -> {
                try { ChildgramParentalSettings.setBlockWidgets(true); }
                catch (Throwable error) { toggleFailure.set(error); }
                finally { blocked.countDown(); }
            });
            expect("parental toggle does not wait for a pending service connection", blocked.await(2, TimeUnit.SECONDS));
            expect("parental toggle succeeds during binding", toggleFailure.get() == null);
            // The toggle queues policy refresh, which queues the kill switch; drain both before connecting.
            instrumentation.waitForIdleSync();
            expect("reblocking closes the pending session before connection", pending.closed() && sessionHandle(pending) == 0);
            instrumentation.runOnMainSync(context::connect);
            expect("pending startup exits after service connection", finished.await(2, TimeUnit.SECONDS));
            expect("reblocked startup is rejected at the final gate", failure.get() instanceof IllegalStateException);
            expect("reblocked startup never calls engine create", context.creates.get() == 0);
            expect("reblocked startup publishes no remote handle", sessionHandle(pending) == 0 && clients(remote).isEmpty());
        } finally {
            // Even a regression holding the policy monitor across bind must not deadlock the UI/test runner.
            // This fake connection has no UI or native work, so failure recovery can release it here directly.
            context.connect();
            starter.join(2000);
            if (starter.isAlive()) {
                starter.interrupt();
                starter.join(2000);
            }
            instrumentation.runOnMainSync(() -> {
                pending.close();
                ChildgramParentalSettings.removePin();
            });
            remote.debugDrop();
        }
    }

    private static final class PendingConnectionContext extends ContextWrapper {
        final CountDownLatch bound = new CountDownLatch(1);
        final AtomicInteger creates = new AtomicInteger();
        final AtomicBoolean connected = new AtomicBoolean();
        final Binder binder = new Binder();
        volatile ServiceConnection callback;

        PendingConnectionContext(Context context) {
            super(context);
            IWidgetEngine engine = (IWidgetEngine) Proxy.newProxyInstance(IWidgetEngine.class.getClassLoader(),
                    new Class<?>[]{IWidgetEngine.class}, (proxy, method, args) -> {
                        if (method.getName().equals("asBinder")) return binder;
                        if (method.getName().equals("create")) { creates.incrementAndGet(); return 1L; }
                        return null;
                    });
            binder.attachInterface(engine, "org.telegram.utils.twidget.IWidgetEngine");
        }

        @Override public Context getApplicationContext() { return this; }
        @Override public boolean bindService(Intent intent, ServiceConnection connection, int flags) {
            callback = connection;
            bound.countDown();
            return true;
        }
        @Override public boolean bindIsolatedService(Intent intent, int flags, String name, Executor executor, ServiceConnection connection) {
            return bindService(intent, connection, flags);
        }
        @Override public void unbindService(ServiceConnection connection) { }

        void connect() {
            ServiceConnection connection = callback;
            if (connection != null && connected.compareAndSet(false, true))
                connection.onServiceConnected(new ComponentName(this, WidgetEngineService.class), binder);
        }
    }

    private static Object firstProcess(WidgetRemoteEngine remote) throws Exception {
        synchronized (field(WidgetRemoteEngine.class, "lock").get(remote)) {
            List<?> processes = (List<?>) field(WidgetRemoteEngine.class, "processes").get(remote);
            return processes.isEmpty() ? null : processes.get(0);
        }
    }

    private static Map<?, ?> clients(WidgetRemoteEngine remote) throws Exception {
        return (Map<?, ?>) field(WidgetRemoteEngine.class, "clients").get(remote);
    }

    private static long sessionHandle(WidgetSandboxSession session) throws Exception {
        return field(WidgetSandboxSession.class, "session").getLong(session);
    }

    private static Field field(Class<?> type, String name) throws Exception {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private void expect(String label, boolean condition) {
        assertions++;
        if (!condition) throw new AssertionError(label);
    }
}
