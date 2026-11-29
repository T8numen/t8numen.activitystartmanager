package t8numen.activitystartmanager;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.IBinder;
import android.os.Process;

import java.util.List;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class HookEntry implements IXposedHookLoadPackage {
    private static final String CLASS_ACTIVITY_STARTER = "com.android.server.wm.ActivityStarter";
    private static final String CLASS_ACTIVITY_STARTER_REQUEST = "com.android.server.wm.ActivityStarter$Request";
    private static final String CLASS_ACTIVITY_RECORD = "com.android.server.wm.ActivityRecord";

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (HookPackagePolicy.PACKAGE_ANDROID.equals(lpparam.packageName)) {
            hookActivityStarter(lpparam.classLoader);
            return;
        }
        if (HookPackagePolicy.isPermissionUiPackage(lpparam.packageName)) {
            PermissionPromptHook.hook(lpparam.packageName);
        }
    }

    private void hookActivityStarter(ClassLoader classLoader) {
        try {
            Class<?> activityStarterClass = XposedHelpers.findClass(CLASS_ACTIVITY_STARTER, classLoader);
            Class<?> requestClass = XposedHelpers.findClass(CLASS_ACTIVITY_STARTER_REQUEST, classLoader);
            Class<?> activityRecordClass = XposedHelpers.findClass(CLASS_ACTIVITY_RECORD, classLoader);
            XposedHelpers.findAndHookMethod(activityStarterClass, "executeRequest", requestClass, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    handleBeforeExecuteRequest(param, activityRecordClass);
                }
            });
            LogUtil.writeLog("hooked android ActivityStarter.executeRequest");
            warmUpRules(classLoader);
        } catch (Throwable throwable) {
            LogUtil.writeLog("hook android ActivityStarter.executeRequest failed: " + throwable);
        }
    }

    private void warmUpRules(ClassLoader classLoader) {
        Thread thread = new Thread(() -> {
            for (int attempt = 0; attempt < 30; attempt++) {
                Context context = getSystemContextFromActivityThread(classLoader);
                if (context != null) {
                    SystemServerBridge.ensureReceivers(context);
                    RuleRepository.forceRefreshAsync(context);
                    ModuleSettingsStore.forceRefreshAsync(context);
                    LogUtil.writeLog("rule cache warmup requested");
                    return;
                }
                try {
                    Thread.sleep(1000L);
                } catch (InterruptedException ignored) {
                    return;
                }
            }
            LogUtil.writeLog("rule cache warmup skipped: system context unavailable");
        }, "ALC-rule-warmup");
        thread.setDaemon(true);
        thread.start();
    }

    private Context getSystemContextFromActivityThread(ClassLoader classLoader) {
        try {
            Class<?> activityThreadClass = XposedHelpers.findClass("android.app.ActivityThread", classLoader);
            Object activityThread = XposedHelpers.callStaticMethod(activityThreadClass, "currentActivityThread");
            if (activityThread == null) {
                return null;
            }
            return (Context) XposedHelpers.callMethod(activityThread, "getSystemContext");
        } catch (Throwable throwable) {
            return null;
        }
    }

    private void handleBeforeExecuteRequest(XC_MethodHook.MethodHookParam param, Class<?> activityRecordClass) {
        ActivityStarterRequestCompat request = ActivityStarterRequestCompat.from(param.args[0]);
        if (request == null) {
            return;
        }

        Intent intent = request.getIntent();
        ActivityInfo activityInfo = request.getActivityInfo();
        Object resolveInfo = request.getResolveInfo();
        String callingPackage = request.getCallingPackage();
        IBinder resultTo = request.getResultTo();
        Context systemContext = getSystemContext(param.thisObject);
        if (systemContext == null || intent == null) {
            return;
        }
        SystemServerBridge.ensureReceivers(systemContext);

        boolean internalReplay = intent.getBooleanExtra(ModuleConfig.EXTRA_INTERNAL_REPLAY, false);
        ActivityRef sourceRef = resolveSourceRef(activityRecordClass, resultTo, callingPackage, systemContext, request);
        if (sourceRef == null) {
            sourceRef = resolveSourceRefFromCallingUid(systemContext, request);
        }
        ActivityRef targetRef = resolveTargetRef(intent, activityInfo, resolveInfo);
        sourceRef = markSystemApp(systemContext, sourceRef);
        targetRef = markSystemApp(systemContext, targetRef);
        if (internalReplay) {
            String askRequestId = intent.getStringExtra(ModuleConfig.EXTRA_ASK_REQUEST_ID);
            if (PermissionBypassController.restoreAskReplay(systemContext, request, intent, askRequestId)) {
                return;
            }
        }
        if (sourceRef == null && internalReplay) {
            sourceRef = ActivityRef.fromPackage(callingPackage == null ? ModuleConfig.MODULE_PACKAGE : callingPackage);
        }
        if (sourceRef == null || targetRef == null) {
            return;
        }

        if (internalReplay) {
            PermissionBypassController.recordInternalReplayAllowed(
                    systemContext,
                    request,
                    sourceRef,
                    targetRef,
                    intent,
                    activityInfo,
                    resolveInfo,
                    callingPackage
            );
            return;
        }

        if (PermissionBypassController.tryBypassPermissionPrompt(
                systemContext,
                request,
                sourceRef,
                targetRef,
                callingPackage
        )) {
            return;
        }

        List<ActivityLaunchRule> rules = RuleRepository.loadRulesFromProvider(systemContext);
        ActivityLaunchRule matchedRule = RuleParser.findEffectiveMatch(rules, sourceRef, targetRef);
        if (matchedRule == null) {
            return;
        }

        RuleAction action = matchedRule.getAction();
        LogUtil.writeDiagnosticLog("rule " + action + " matched: "
                + sourceRef.getDisplayName() + " -> " + targetRef.getDisplayName());
        if (action == RuleAction.DISAGREE) {
            RecentLaunchRecordStore.saveAsync(systemContext, "DISAGREE", sourceRef, targetRef);
            param.setResult(Integer.valueOf(FrameworkCompat.getStartAborted()));
            return;
        }
        if (action == RuleAction.AGREE) {
            RecentLaunchRecordStore.saveAsync(systemContext, "AGREE", sourceRef, targetRef);
            PermissionBypassController.recordAgree(
                    systemContext,
                    sourceRef,
                    targetRef,
                    intent,
                    activityInfo,
                    resolveInfo,
                    callingPackage
            );
            return;
        }
        if (HookPackagePolicy.isAskExempt(sourceRef, targetRef, matchedRule)) {
            RecentLaunchRecordStore.saveAsync(systemContext, "ASK_EXEMPT", sourceRef, targetRef);
            LogUtil.writeDiagnosticLog("ask exempted: " + describeRef(sourceRef) + " -> " + describeRef(targetRef));
            return;
        }
        Intent askIntent = new Intent(intent);
        askIntent.removeExtra(ModuleConfig.EXTRA_INTERNAL_REPLAY);
        String requestId = PendingAskStore.newRequestId();
        AskLaunchRegistry.record(
                requestId,
                sourceRef,
                targetRef,
                askIntent,
                activityInfo,
                resolveInfo,
                callingPackage
        );
        RecentLaunchRecordStore.saveAsync(systemContext, "ASK", sourceRef, targetRef);
        PendingAskStore.saveAsync(systemContext, requestId, sourceRef, targetRef, askIntent);
        param.setResult(Integer.valueOf(FrameworkCompat.getStartAborted()));
        LogUtil.writeDiagnosticLog("ask pending saved and original launch aborted request=" + requestId + ": "
                + describeRef(sourceRef) + " -> " + describeRef(targetRef));
    }

    private Context getSystemContext(Object activityStarter) {
        try {
            Object service = XposedHelpers.getObjectField(activityStarter, "mService");
            return (Context) XposedHelpers.getObjectField(service, "mContext");
        } catch (Throwable throwable) {
            LogUtil.writeLog("get system context failed: " + throwable);
            return null;
        }
    }

    private ActivityRef resolveSourceRef(Class<?> activityRecordClass, IBinder resultTo, String callingPackage,
            Context systemContext, ActivityStarterRequestCompat request) {
        Object sourceRecord = null;
        if (resultTo != null) {
            try {
                sourceRecord = XposedHelpers.callStaticMethod(activityRecordClass, "isInAnyTask", resultTo);
            } catch (Throwable throwable) {
                LogUtil.writeLog("resolve source activity from resultTo failed: " + throwable);
            }
        }
        if (sourceRecord == null) {
            return ActivityRef.fromPackage(callingPackage);
        }
        String packageName = (String) XposedHelpers.getObjectField(sourceRecord, "packageName");
        String shortComponentName = (String) XposedHelpers.getObjectField(sourceRecord, "shortComponentName");

        // A start delegated through the system resolver/chooser (startActivityAsCaller)
        // carries the resolver's own ActivityRecord in resultTo, so attributing the start
        // to that record hides the real origin behind a system app and the wildcard
        // patterns ("*") — which deliberately skip system apps — never match it. Measured
        // on HyperOS (2026-11-29): Zhihu splash-ad jumps delegated by the resolver
        // resolved to com.android.intentresolver and passed every rule without a trace.
        //
        // Re-attribute such starts to the resolver's launched origin, but only when the
        // delegation is fully confirmed; anything inconclusive keeps the system
        // attribution, so system-internal flows are never newly intercepted:
        //  1. the delegating surface is confirmed to be a system app in the user space of
        //     its own record (successful ApplicationInfo query AND the queried uid matches
        //     the record's uid — a failed lookup or a same-named package from a different
        //     user space is not evidence);
        //  2. the request came through the framework delegation entry
        //     (Request.reason == "startActivityAsCaller");
        //  3. the request's calling identity matches the record's original launcher
        //     identity, both being valid non-negative uids
        //     (startActivityAsCaller builds the request from launchedFromPackage and
        //     launchedFromUid, so this holds by construction and rejects starts the system
        //     surface initiated on its own);
        //  4. the origin package is confirmed to be a non-system app in the user space of
        //     its own uid.
        //
        // Only the origin package can be restored; the original Activity class of the
        // delegated start is not recoverable, so component-exact source rules do not
        // match delegated starts.
        int surfaceUid = -1;
        int surfaceUserId = -1;
        try {
            surfaceUid = (Integer) XposedHelpers.callMethod(sourceRecord, "getUid");
            surfaceUserId = XposedHelpers.getIntField(sourceRecord, "mUserId");
        } catch (Throwable throwable) {
            LogUtil.writeLog("resolve source record identity failed: " + throwable);
        }
        boolean confirmedSystem = surfaceUid >= 0 && surfaceUserId >= 0
                && Boolean.TRUE.equals(isConfirmedSystemAppInUser(systemContext, packageName,
                        surfaceUserId, surfaceUid));
        boolean delegated = confirmedSystem
                && request != null
                && ModuleConfig.REASON_START_ACTIVITY_AS_CALLER.equals(request.getReason());
        if (delegated) {
            String originPackage = (String) XposedHelpers.getObjectField(sourceRecord, "launchedFromPackage");
            int originUid = XposedHelpers.getIntField(sourceRecord, "launchedFromUid");
            delegated = originPackage != null
                    && request.getCallingUidRaw() >= 0
                    && originUid == request.getCallingUidRaw()
                    && originUid >= 0
                    && Boolean.FALSE.equals(isConfirmedSystemAppInUser(systemContext, originPackage,
                            originUid / 100000, originUid));
        }
        if (delegated) {
            return ActivityRef.fromPackage((String) XposedHelpers.getObjectField(sourceRecord, "launchedFromPackage"));
        }
        return ActivityRef.fromShortComponent(packageName, shortComponentName);
    }

    /** Tri-state system-app check inside one user space: TRUE/FALSE on a successful
     * ApplicationInfo query whose uid equals the uid of the identity being verified, null
     * otherwise (query failure, package absent for that user, or a same-named package from
     * a different user space). A failed lookup and a mismatched uid are both "unknown" —
     * neither is evidence of a system app, and isSystemPackage's fail-open-to-false must
     * not decide re-attribution. */
    private Boolean isConfirmedSystemAppInUser(Context context, String packageName, int userId, int expectedUid) {
        if (context == null || packageName == null || userId < 0 || expectedUid < 0) {
            return null;
        }
        if (HookPackagePolicy.PACKAGE_ANDROID.equals(packageName)) {
            return Boolean.TRUE;
        }
        try {
            Object info;
            try {
                info = XposedHelpers.callMethod(context.getPackageManager(),
                        "getApplicationInfoAsUser", packageName, 0, userId);
            } catch (Throwable userApiUnavailable) {
                // Fallback queries the default user space; the uid match below turns a
                // same-named package from a different user into "unknown" instead of
                // letting its flags decide.
                info = context.getPackageManager().getApplicationInfo(packageName, 0);
            }
            if (!(info instanceof ApplicationInfo)) {
                return null;
            }
            ApplicationInfo applicationInfo = (ApplicationInfo) info;
            if (applicationInfo.uid != expectedUid) {
                return null;
            }
            return isSystemUid(applicationInfo.uid)
                    || (applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0
                    || (applicationInfo.flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0;
        } catch (Throwable throwable) {
            return null;
        }
    }

    private ActivityRef resolveSourceRefFromCallingUid(Context context, ActivityStarterRequestCompat request) {
        int callingUid = request == null ? -1 : request.getCallingUid();
        if (context == null || callingUid < 0) {
            return null;
        }
        try {
            PackageManager packageManager = context.getPackageManager();
            String[] packages = packageManager.getPackagesForUid(callingUid);
            if (packages != null && packages.length > 0) {
                return ActivityRef.fromPackage(packages[0])
                        .withSystemApp(isSystemUid(callingUid) || isSystemPackage(context, packages[0]));
            }
        } catch (Throwable throwable) {
            LogUtil.writeLog("resolve source package from uid failed: " + throwable);
        }
        return null;
    }

    private ActivityRef markSystemApp(Context context, ActivityRef ref) {
        if (ref == null || ref.isSystemApp()) {
            return ref;
        }
        return ref.withSystemApp(isSystemPackage(context, ref.getPackageName()));
    }

    private boolean isSystemPackage(Context context, String packageName) {
        if (context == null || packageName == null) {
            return false;
        }
        if (HookPackagePolicy.PACKAGE_ANDROID.equals(packageName)) {
            return true;
        }
        try {
            ApplicationInfo applicationInfo = context.getPackageManager().getApplicationInfo(packageName, 0);
            return isSystemUid(applicationInfo.uid)
                    || (applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0
                    || (applicationInfo.flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0;
        } catch (Throwable throwable) {
            return false;
        }
    }

    private boolean isSystemUid(int uid) {
        return uid >= 0 && uid < Process.FIRST_APPLICATION_UID;
    }

    private ActivityRef resolveTargetRef(Intent intent, ActivityInfo activityInfo, Object resolveInfo) {
        if (activityInfo != null) {
            return ActivityRef.fromActivityInfo(activityInfo);
        }
        ActivityInfo resolvedActivityInfo = resolveActivityInfo(resolveInfo);
        if (resolvedActivityInfo != null) {
            return ActivityRef.fromActivityInfo(resolvedActivityInfo);
        }
        ComponentName componentName = intent.getComponent();
        if (componentName != null) {
            return ActivityRef.fromComponent(componentName);
        }
        if (intent.getPackage() != null) {
            return ActivityRef.fromPackage(intent.getPackage());
        }
        return null;
    }

    private ActivityInfo resolveActivityInfo(Object resolveInfo) {
        if (resolveInfo instanceof ResolveInfo) {
            return ((ResolveInfo) resolveInfo).activityInfo;
        }
        try {
            Object value = XposedHelpers.getObjectField(resolveInfo, "activityInfo");
            if (value instanceof ActivityInfo) {
                return (ActivityInfo) value;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private String describeRef(ActivityRef ref) {
        if (ref == null) {
            return "<null>";
        }
        return ref.getDisplayName();
    }

}
