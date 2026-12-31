package top.nkbe.npatch.loader;

import android.accounts.AccountManager;
import android.content.ComponentName;
import android.content.ContentProviderClient;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import top.nkbe.npatch.share.Constants;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

public class GmsRedirector {
    private static final String TAG = "NPatch-GmsRedirect";
    private static final String REAL_GMS = Constants.REAL_GMS_PACKAGE_NAME;
    private static final String CHOOSE_ACCOUNT_ACTION =
            "com.google.android.gms.common.account.CHOOSE_ACCOUNT";
    private static final ComponentName SYSTEM_ACCOUNT_PICKER = ComponentName.unflattenFromString(
            "android/.accounts.ChooseTypeAndAccountActivity");

    // 鎖定社群主流的 MicroG 套件名稱
    private static final String[] MICROG_PACKAGES = {
            "app.morphe.android.gms",     // Morphe MicroG (推薦)
            "app.revanced.android.gms",   // ReVanced GmsCore
            "org.microg.gms",             // Original MicroG
    };

    private static Context appContext = null;
    private static String targetGms = null;
    private static String targetChimeraAuthority = null;
    private static boolean realGmsAvailable = false;
    private static String originalSignature;
    private static String vendorPackage = null;
    private static String vendorBase = null;

    public static void activate(Context context, String origSig, String vendor, ClassLoader appClassLoader) {
        appContext = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        originalSignature = origSig;
        if (vendor != null && !vendor.isEmpty()) {
            vendorPackage = vendor + ".android.gms";
        }

        targetGms = findInstalledMicroG(context);
        if (targetGms == null) {
            Log.w(TAG, "No MicroG/GmsCore found! GMS redirect disabled.");
            return;
        }

        Log.i(TAG, "Activating GMS redirect: " + REAL_GMS + " -> " + targetGms);
        targetChimeraAuthority = targetGms + ".chimera";
        realGmsAvailable = !REAL_GMS.equals(targetGms) && isPackageInstalled(context, REAL_GMS);
        vendorBase = targetGms.endsWith(".android.gms")
                ? targetGms.substring(0, targetGms.length() - ".android.gms".length())
                : null;
        if ("com.google".equals(vendorBase)) vendorBase = null;

        setupC2dmRedirects();

        hookCreatePackageContext();

        hookIntentSetPackage();
        hookIntentSetAction();
        hookIntentGetAction();
        hookIntentSetComponent();
        hookIntentResolve();
        hookIntentPutAccountTypes();
        hookAccountManagerGetAccountsByType();
        hookContentResolverAcquire();
        hookPackageManagerGetPackageInfo(context);

        Log.i(TAG, "GMS redirect hooks installed");
    }

    private static boolean isPackageInstalled(Context context, String pkg) {
        try {
            context.getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    private static String findInstalledMicroG(Context context) {
        PackageManager pm = context.getPackageManager();
        // Vendor-specific package first (e.g. app.morphe.android.gms), then known community builds.
        if (vendorPackage != null) {
            try {
                pm.getPackageInfo(vendorPackage, 0);
                return vendorPackage;
            } catch (PackageManager.NameNotFoundException ignored) {}
        }
        for (String pkg : MICROG_PACKAGES) {
            try {
                pm.getPackageInfo(pkg, 0);
                return pkg;
            } catch (PackageManager.NameNotFoundException ignored) {}
        }
        return null;
    }

    private static String redirectPackage(String pkg) {
        if (REAL_GMS.equals(pkg) || "com.google.android.gsf".equals(pkg)) {
            return targetGms;
        }
        return null;
    }

    // Map standard location actions to vendor namespace (e.g. app.morphe.android.location).
    private static final String LOCATION_ACTION_PREFIX = "com.google.android.location.";

    private static String vendorLocationAction(String action) {
        if (vendorBase == null || action == null || !action.startsWith(LOCATION_ACTION_PREFIX)) {
            return null;
        }
        return vendorBase + action.substring("com.google".length());
    }

    private static final String CHIMERA_AUTHORITY = REAL_GMS + ".chimera";
    private static final Uri REAL_CHIMERA_URI = Uri.parse("content://" + CHIMERA_AUTHORITY);
    private static final String SERVICE_INTENT_CALL = "serviceIntentCall";
    private static final String SERVICE_ACTION_KEY = "serviceActionBundleKey";
    private static final String MODULE_INSTALL_ACTION =
            REAL_GMS + ".chimera.container.moduleinstall.ModuleInstallService.START";
    private static final String VISION_DEPENDENCY_ACTION =
            REAL_GMS + ".vision.DEPENDENCY";
    // Tracks whether the preceding chimera query targeted a real-GMS ML Kit/Vision module.
    private static final ThreadLocal<Boolean> keepRealGmsLoader = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> bypassChimeraRedirect = new ThreadLocal<>();

    private static final String DYNAMITE_MODULE_CLASS = REAL_GMS + ".dynamite.DynamiteModule";
    private static final String MAPS_PACKAGE_PREFIX = REAL_GMS + ".maps.";

    private static boolean shouldRoutePackageContextToMicroG() {
        boolean fromDynamite = false;
        for (StackTraceElement frame : new Throwable().getStackTrace()) {
            String name = frame.getClassName();
            if (name.startsWith(MAPS_PACKAGE_PREFIX)) return true;
            if (DYNAMITE_MODULE_CLASS.equals(name)) fromDynamite = true;
        }
        return fromDynamite && !Boolean.TRUE.equals(keepRealGmsLoader.get());
    }

    private static boolean isRealGmsOnlyAction(String action) {
        return realGmsAvailable && (
                MODULE_INSTALL_ACTION.equals(action)
                        || VISION_DEPENDENCY_ACTION.equals(action)
        );
    }

    private static boolean isRealGmsOnlyIntent(Intent intent) {
        return intent != null && isRealGmsOnlyAction(intent.getAction());
    }

    private static void restoreRealGmsTarget(Intent intent) {
        if (!isRealGmsOnlyIntent(intent)) return;
        if (targetGms.equals(intent.getPackage())) {
            intent.setPackage(REAL_GMS);
        }
        ComponentName cn = intent.getComponent();
        if (cn != null && targetGms.equals(cn.getPackageName())) {
            intent.setComponent(new ComponentName(REAL_GMS, cn.getClassName()));
        }
    }

    private static boolean isRealGmsDynamiteModule(String moduleId) {
        return moduleId != null && (
                moduleId.startsWith("com.google.android.gms.vision.")
                        || moduleId.startsWith("com.google.android.gms.mlkit")
                        || moduleId.equals("com.google.android.gms.tflite_dynamite")
                        || moduleId.startsWith("com.google.mlkit.dynamite.")
        );
    }

    // Route createPackageContext(REAL_GMS) from DynamiteModule and Maps to targetGms
    // so that modules load via microG unless explicitly pinned to real GMS.
    private static void hookCreatePackageContext() {
        XC_MethodHook hook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (param.args.length == 0 || !REAL_GMS.equals(param.args[0])) return;
                if (!shouldRoutePackageContextToMicroG()) return;
                Log.d(TAG, "Routing package context: " + REAL_GMS + " -> " + targetGms);
                param.args[0] = targetGms;
            }
        };
        for (String className : new String[]{"android.app.ContextImpl", "android.content.ContextWrapper"}) {
            try {
                XposedBridge.hookAllMethods(Class.forName(className), "createPackageContext", hook);
            } catch (Throwable ignored) {
            }
        }
    }

    private static boolean isRealGmsChimeraConfigUri(Uri uri) {
        List<String> segments = uri.getPathSegments();
        if (segments.size() != 2 || !"api".equals(segments.get(0))) return false;
        String version = segments.get(1);
        int start = !version.isEmpty() && version.charAt(0) == '-' ? 1 : 0;
        if (start >= version.length()) return false;
        for (int i = start; i < version.length(); i++) {
            char c = version.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    private static String redirectAuthority(Uri uri) {
        if (uri == null) return null;
        String authority = uri.getAuthority();
        if (realGmsAvailable && CHIMERA_AUTHORITY.equals(authority)) {
            if (isRealGmsChimeraConfigUri(uri)) {
                return null;
            }
            String moduleId = uri.getLastPathSegment();
            if (moduleId != null) {
                if (isRealGmsDynamiteModule(moduleId)) {
                    keepRealGmsLoader.set(true);
                    Log.d(TAG, "Keeping real GMS chimera module: " + moduleId);
                    return null;
                }
                keepRealGmsLoader.remove();
            }
        }
        return redirectAuthority(authority);
    }

    private static String redirectAuthority(String authority) {
        if (authority == null) return null;
        if (authority.startsWith(REAL_GMS + ".")) {
            return targetGms + authority.substring(REAL_GMS.length());
        }
        if (authority.equals(REAL_GMS)) {
            return targetGms;
        }
        if (authority.startsWith("com.google.android.gsf")) {
            return authority.replace("com.google.android.gsf", targetGms);
        }
        return null;
    }

    // C2DM intent action -> vendor-namespaced equivalent, derived from targetGms.
    // Empty unless targetGms uses a vendor c2dm namespace (e.g. app.morphe.android.gms).
    private static String vendorC2dmPrefix = null;
    private static final Map<String, String> c2dmRedirectMap = new HashMap<>();
    private static final String[] C2DM_STANDARD_ACTIONS = {
            "com.google.android.c2dm.intent.REGISTER",
            "com.google.android.c2dm.intent.RECEIVE",
            "com.google.android.c2dm.intent.UNREGISTER",
            "com.google.android.c2dm.intent.REGISTRATION",
    };

    /**
     * Derive the vendor c2dm action prefix from targetGms and populate c2dmRedirectMap.
     * e.g. "app.morphe.android.gms" -> "app.morphe.android.c2dm".
     * For forks that use the standard c2dm actions (e.g. org.microg.gms), the prefix
     * stays null and the map stays empty (no redirect).
     */
    private static void setupC2dmRedirects() {
        vendorC2dmPrefix = null;
        c2dmRedirectMap.clear();
        if (targetGms != null && targetGms.endsWith(".android.gms")) {
            vendorC2dmPrefix = targetGms.substring(0, targetGms.length() - ".android.gms".length()) + ".android.c2dm";
            for (String standard : C2DM_STANDARD_ACTIONS) {
                c2dmRedirectMap.put(standard, vendorC2dmPrefix + standard.substring("com.google.android.c2dm".length()));
            }
            Log.i(TAG, "C2DM redirect prefix derived: " + vendorC2dmPrefix);
        } else {
            Log.i(TAG, "C2DM redirect disabled for targetGms: " + targetGms);
        }
    }

    private static String redirectAction(String action) {
        if (action == null) return null;
        if (isChooseAccountAction(action) || isRealGmsOnlyAction(action)) return null;
        String redirected = c2dmRedirectMap.get(action);
        if (redirected != null) return redirected;
        String locationAction = vendorLocationAction(action);
        if (locationAction != null) {
            Log.d(TAG, "Redirecting location action: " + action + " -> " + locationAction);
            return locationAction;
        }
        if (targetGms != null && !REAL_GMS.equals(targetGms) && targetGms.endsWith(".android.gms")) {
            String prefix = "com.google.android.gms.";
            if (action.startsWith(prefix)) {
                String vendorAction = targetGms + action.substring(prefix.length() - 1);
                Log.d(TAG, "Redirecting GMS action: " + action + " -> " + vendorAction);
                return vendorAction;
            }
        }
        return null;
    }

    private static boolean isChooseAccountAction(String action) {
        return CHOOSE_ACCOUNT_ACTION.equals(action)
                || (targetGms != null
                && (targetGms + ".common.account.CHOOSE_ACCOUNT").equals(action));
    }

    private static void routeChooseAccountToSystem(Intent intent) {
        if (intent == null || SYSTEM_ACCOUNT_PICKER == null
                || !isChooseAccountAction(intent.getAction())) {
            return;
        }
        if (!SYSTEM_ACCOUNT_PICKER.equals(intent.getComponent()) || intent.getPackage() != null) {
            Log.d(TAG, "Routing CHOOSE_ACCOUNT directly to the system account picker");
            intent.setComponent(SYSTEM_ACCOUNT_PICKER);
            intent.setPackage(null);
        }
    }

    // The Google accounts microG can issue tokens for live under its own account type.
    private static String remapAccountType(String type) {
        return vendorBase != null && "com.google".equals(type) ? vendorBase : type;
    }

    private static void hookIntentPutAccountTypes() {
        try {
            XposedHelpers.findAndHookMethod(Intent.class, "putExtra", String.class, String[].class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (!"allowableAccountTypes".equals(param.args[0]) || param.args[1] == null
                                    || !isChooseAccountAction(((Intent) param.thisObject).getAction())) {
                                return;
                            }
                            String[] types = ((String[]) param.args[1]).clone();
                            for (int i = 0; i < types.length; i++) {
                                types[i] = remapAccountType(types[i]);
                            }
                            Log.d(TAG, "Remapping CHOOSE_ACCOUNT account types to " + String.join(",", types));
                            param.args[1] = types;
                        }
                    });
        } catch (Throwable t) {
            Log.e(TAG, "Failed to hook Intent.putExtra for account types", t);
        }
    }

    private static void hookAccountManagerGetAccountsByType() {
        try {
            XposedHelpers.findAndHookMethod(AccountManager.class, "getAccountsByType", String.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            param.args[0] = remapAccountType((String) param.args[0]);
                        }
                    });
        } catch (Throwable t) {
            Log.e(TAG, "Failed to hook AccountManager.getAccountsByType", t);
        }
    }

    private static void hookIntentSetPackage() {
        try {
            XposedBridge.hookAllMethods(Intent.class, "setPackage", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Intent intent = (Intent) param.thisObject;
                    if (isChooseAccountAction(intent.getAction())) {
                        param.args[0] = null;
                        return;
                    }
                    if (isRealGmsOnlyIntent(intent)) return;
                    String pkg = (String) param.args[0];
                    String redirected = redirectPackage(pkg);
                    if (redirected != null) param.args[0] = redirected;
                }
            });
        } catch (Throwable t) {
            Log.e(TAG, "Failed to hook Intent.setPackage", t);
        }
    }


    // Hook Intent.setAction to rewrite c2dm actions for microG-RE.
    private static void hookIntentSetAction() {
        try {
            XposedBridge.hookAllMethods(Intent.class, "setAction", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    String action = (String) param.args[0];
                    String redirected = redirectAction(action);
                    if (redirected != null) {
                        Log.d(TAG, "Redirecting c2dm action: " + action + " -> " + redirected);
                        param.args[0] = redirected;
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Intent intent = (Intent) param.thisObject;
                    routeChooseAccountToSystem(intent);
                    restoreRealGmsTarget(intent);
                }
            });
        } catch (Throwable t) {
            Log.e(TAG, "Failed to hook Intent.setAction", t);
        }
    }

    // Hook Intent.getAction to reverse-map only the incoming FCM RECEIVE action.
    // A vendor microG-RE (e.g. Morphe MicroG) delivers push messages with the
    // vendor-namespaced action "<vendor>.android.c2dm.intent.RECEIVE", but the
    // app's Firebase messaging code only recognizes the standard
    // "com.google.android.c2dm.intent.RECEIVE". This is a read-side shim only:
    // REGISTER/UNREGISTER/REGISTRATION are NOT reversed, so outgoing registration
    // keeps the standard -> vendor redirect.

    private static void hookIntentGetAction() {
        try {
            XposedBridge.hookAllMethods(Intent.class, "getAction", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    String action = (String) param.getResult();
                    if (vendorC2dmPrefix != null && action != null && action.equals(vendorC2dmPrefix + ".intent.RECEIVE")) {
                        String standard = "com.google.android.c2dm.intent.RECEIVE";
                        Log.d(TAG, "Redirecting c2dm action (getAction): " + action + " -> " + standard);
                        param.setResult(standard);
                    }
                }
            });
        } catch (Throwable t) {
            Log.e(TAG, "Failed to hook Intent.getAction", t);
        }
    }

    private static void hookIntentSetComponent() {
        try {
            XposedBridge.hookAllMethods(Intent.class, "setComponent", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (isRealGmsOnlyIntent((Intent) param.thisObject)) return;
                    ComponentName cn = (ComponentName) param.args[0];
                    if (cn != null) {
                        String redirected = redirectPackage(cn.getPackageName());
                        if (redirected != null) {
                            param.args[0] = new ComponentName(redirected, cn.getClassName());
                        }
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Intent intent = (Intent) param.thisObject;
                    routeChooseAccountToSystem(intent);
                    restoreRealGmsTarget(intent);
                }
            });
        } catch (Throwable t) {
            Log.e(TAG, "Failed to hook Intent.setComponent", t);
        }
    }

    private static void hookIntentResolve() {
        try {
            XposedBridge.hookAllConstructors(Intent.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Intent intent = (Intent) param.thisObject;
                    if (isRealGmsOnlyIntent(intent)) return;
                    ComponentName cn = intent.getComponent();
                    if (cn != null) {
                        String redirected = redirectPackage(cn.getPackageName());
                        if (redirected != null) {
                            intent.setComponent(new ComponentName(redirected, cn.getClassName()));
                        }
                    }
                    String pkg = intent.getPackage();
                    if (pkg != null) {
                        String redirected = redirectPackage(pkg);
                        if (redirected != null) {
                            intent.setPackage(redirected);
                        }
                    }
                    // Rewrite c2dm actions passed via constructor
                    String action = intent.getAction();
                    if (action != null) {
                        String redirectedAction = redirectAction(action);
                        if (redirectedAction != null) {
                            Log.d(TAG, "Redirecting c2dm action (constructor): " + action + " -> " + redirectedAction);
                            intent.setAction(redirectedAction);
                        }
                    }
                    routeChooseAccountToSystem(intent);
                }
            });
        } catch (Throwable t) {
            Log.e(TAG, "Failed to hook Intent constructors", t);
        }
    }

    private static Bundle resolveViaRealChimera(String arg, Bundle extras) {
        if (appContext == null) return null;
        Boolean prev = bypassChimeraRedirect.get();
        bypassChimeraRedirect.set(true);
        ContentProviderClient client = null;
        try {
            client = appContext.getContentResolver().acquireUnstableContentProviderClient(REAL_CHIMERA_URI);
            return client != null ? client.call(SERVICE_INTENT_CALL, arg, extras) : null;
        } catch (Throwable t) {
            Log.w(TAG, "Failed to call real GMS chimera", t);
            return null;
        } finally {
            if (client != null) client.close();
            if (prev == null) bypassChimeraRedirect.remove();
            else bypassChimeraRedirect.set(prev);
        }
    }

    // GmsClient resolves service intents via client.call("serviceIntentCall"),
    // bypassing ContentResolver.call and the chimera URI path check.
    private static void hookContentProviderClientCall() {
        if (!realGmsAvailable) return;
        try {
            XposedBridge.hookAllMethods(ContentProviderClient.class, "call", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args.length != 3 && param.args.length != 4) return;
                    if (Boolean.TRUE.equals(bypassChimeraRedirect.get())) return;
                    int methodIdx = param.args.length == 4 ? 1 : 0;
                    if (param.args.length == 4) {
                        Object auth = param.args[0];
                        if (!CHIMERA_AUTHORITY.equals(auth) && !targetChimeraAuthority.equals(auth)) return;
                    }
                    if (!SERVICE_INTENT_CALL.equals(param.args[methodIdx])) return;
                    if (!(param.args[methodIdx + 2] instanceof Bundle)) return;
                    Bundle extras = (Bundle) param.args[methodIdx + 2];
                    String action = extras.getString(SERVICE_ACTION_KEY);
                    if (!isRealGmsOnlyAction(action)) return;
                    Bundle res = resolveViaRealChimera((String) param.args[methodIdx + 1], extras);
                    if (res != null) {
                        Log.d(TAG, "Resolved via real GMS chimera: " + action);
                        param.setResult(res);
                    }
                }
            });
        } catch (Throwable t) {
            Log.e(TAG, "Failed to hook ContentProviderClient.call", t);
        }
    }

    private static void hookContentResolverAcquire() {
        try {
            for (String method : new String[]{
                    "acquireProvider", "acquireContentProviderClient",
                    "acquireUnstableProvider", "acquireUnstableContentProviderClient"
            }) {
                try {
                    XposedBridge.hookAllMethods(ContentResolver.class, method, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (Boolean.TRUE.equals(bypassChimeraRedirect.get())) return;
                            if (param.args[0] instanceof Uri) {
                                Uri uri = (Uri) param.args[0];
                                String newAuth = redirectAuthority(uri);
                                if (newAuth != null) {
                                    param.args[0] = uri.buildUpon().authority(newAuth).build();
                                }
                            } else if (param.args[0] instanceof String) {
                                String newAuth = redirectAuthority((String) param.args[0]);
                                if (newAuth != null) {
                                    param.args[0] = newAuth;
                                }
                            }
                        }
                    });
                } catch (Throwable ignored) {}
            }

            hookContentProviderClientCall();

            // 攔截 ContentResolver.call，遇到 SecurityException 則自動重試
            try {
                XposedBridge.hookAllMethods(ContentResolver.class, "call", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        for (int i = 0; i < param.args.length; i++) {
                            if (param.args[i] instanceof Uri) {
                                Uri uri = (Uri) param.args[i];
                                String newAuth = redirectAuthority(uri);
                                if (newAuth != null) {
                                    param.args[i] = uri.buildUpon().authority(newAuth).build();
                                }
                            } else if (param.args[i] instanceof String && i == 0) {
                                String newAuth = redirectAuthority((String) param.args[i]);
                                if (newAuth != null) {
                                    param.args[i] = newAuth;
                                }
                            }
                        }
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (param.getThrowable() instanceof SecurityException) {
                            String msg = param.getThrowable().getMessage();
                            if (msg != null && (msg.contains("GoogleCertificatesRslt") ||
                                    msg.contains("not allowed") ||
                                    msg.contains("Access denied"))) {
                                Log.i(TAG, "GMS rejected call, retrying with MicroG");
                                for (int i = 0; i < param.args.length; i++) {
                                    if (param.args[i] instanceof Uri) {
                                        Uri uri = (Uri) param.args[i];
                                        String authority = uri.getAuthority();
                                        if (authority != null && authority.contains(REAL_GMS)) {
                                            param.args[i] = uri.buildUpon()
                                                    .authority(authority.replace(REAL_GMS, targetGms))
                                                    .build();
                                        }
                                    } else if (param.args[i] instanceof String && i == 0) {
                                        String s = (String) param.args[i];
                                        if (s.contains(REAL_GMS)) {
                                            param.args[i] = s.replace(REAL_GMS, targetGms);
                                        }
                                    }
                                }
                                param.setThrowable(null);
                                param.setResult(null);
                            }
                        }
                    }
                });
            } catch (Throwable ignored) {}
        } catch (Throwable t) {
            Log.e(TAG, "Failed to hook ContentResolver", t);
        }
    }

    private static void hookPackageManagerGetPackageInfo(Context context) {
        try {
            XposedHelpers.findAndHookMethod(
                    context.getPackageManager().getClass(),
                    "getPackageInfo",
                    String.class, int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            // Redirect package name query: "com.google.android.gms" -> microG-RE
                            String pkg = (String) param.args[0];
                            String redirected = redirectPackage(pkg);
                            if (redirected != null) {
                                Log.d(TAG, "Redirecting getPackageInfo: " + pkg + " -> " + redirected);
                                param.args[0] = redirected;
                            }
                        }

                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            PackageInfo pi = (PackageInfo) param.getResult();
                            if (pi != null && targetGms != null) {
                                if (targetGms.equals(pi.packageName) && (((int) param.args[1]) & PackageManager.GET_SIGNATURES) != 0) {
                                    if (originalSignature != null && !originalSignature.isEmpty()) {
                                        try {
                                            pi.signatures = new Signature[]{new Signature(originalSignature)};
                                        } catch (Throwable ignored) {}
                                    }
                                }
                            }
                        }
                    }
            );
        } catch (Throwable t) {
            Log.e(TAG, "Failed to hook PackageManager.getPackageInfo", t);
        }
    }
}