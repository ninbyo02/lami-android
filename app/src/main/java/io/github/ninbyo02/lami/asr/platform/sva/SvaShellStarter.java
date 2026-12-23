package io.github.ninbyo02.lami.asr.platform.sva;

import android.content.AttributionSource;
import android.content.Context;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import android.os.UserHandle;
import android.util.Log;

/** Entry point for the DSP service launched by LAMI's paired, local ADB client. */
public final class SvaShellStarter {
    private static IBinder appLifetime;

    private SvaShellStarter() { }

    public static void main(String[] args) {
        if (Process.myUid() != 2000 || args.length != 3) System.exit(1);
        try {
            if (Looper.getMainLooper() == null) Looper.prepareMainLooper();
            String packageName = args[0];
            int appUid = Integer.parseInt(args[1]);
            String token = args[2];
            UserHandle user = UserHandle.getUserHandleForUid(appUid);
            // app_process runs with ADB shell identity, which can use the platform context APIs.
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Object thread = activityThread.getMethod("systemMain").invoke(null);
            Context system = (Context) activityThread.getMethod("getSystemContext").invoke(thread);
            Context app = (Context) Context.class.getMethod("createPackageContextAsUser", String.class,
                    int.class, UserHandle.class).invoke(system, packageName,
                    Context.CONTEXT_INCLUDE_CODE | Context.CONTEXT_IGNORE_SECURITY, user);
            if (app.getApplicationInfo().uid != appUid) throw new SecurityException("SVA application identity changed");
            SvaShellService service = new SvaShellService(app);
            int userId = (int) UserHandle.class.getMethod("getIdentifier").invoke(user);
            appLifetime = deliver(packageName + ".sva-shell", userId, token, service);
            if (appLifetime == null || !appLifetime.pingBinder()) throw new IllegalStateException("LAMI did not accept DSP service");
            appLifetime.linkToDeath(() -> Process.killProcess(Process.myPid()), 0);
            Log.i("LamiSva", "local_shell_started");
            Looper.loop();
        } catch (Throwable failure) {
            Log.e("LamiSva", "local_shell_start_failed", failure);
        }
        System.exit(1);
    }

    private static IBinder deliver(String authority, int userId, String token, IBinder service) throws Exception {
        Object manager = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null);
        Class<?> managerClass = Class.forName("android.app.IActivityManager");
        IBinder providerToken = new Binder();
        Object holder = managerClass.getMethod("getContentProviderExternal", String.class, int.class,
                IBinder.class, String.class).invoke(manager, authority, userId, providerToken, "LAMI DSP");
        if (holder == null) throw new IllegalStateException("LAMI DSP provider unavailable");
        try {
            Object provider = holder.getClass().getField("provider").get(holder);
            Bundle extras = new Bundle();
            extras.putBinder("service", service);
            AttributionSource source = new AttributionSource.Builder(Process.myUid())
                    .setPackageName("com.android.shell").build();
            Bundle reply = (Bundle) Class.forName("android.content.IContentProvider").getMethod("call",
                    AttributionSource.class, String.class, String.class, String.class, Bundle.class)
                    .invoke(provider, source, authority, "connect", token, extras);
            return reply == null ? null : reply.getBinder("lifetime");
        } finally {
            try {
                managerClass.getMethod("removeContentProviderExternalAsUser", String.class, IBinder.class, int.class)
                        .invoke(manager, authority, providerToken, userId);
            } catch (NoSuchMethodException ignored) {
                try {
                    managerClass.getMethod("removeContentProviderExternal", String.class, IBinder.class)
                            .invoke(manager, authority, providerToken);
                } catch (ReflectiveOperationException failure) {
                    Log.w("LamiSva", "local_shell_provider_release_failed", failure);
                }
            } catch (ReflectiveOperationException failure) {
                Log.w("LamiSva", "local_shell_provider_release_failed", failure);
            }
        }
    }
}
