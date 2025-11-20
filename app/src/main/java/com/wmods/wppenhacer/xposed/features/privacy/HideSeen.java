package com.wmods.wppenhacer.xposed.features.privacy;

import androidx.annotation.NonNull;

import com.wmods.wppenhacer.xposed.core.Feature;
import com.wmods.wppenhacer.xposed.core.WppCore;
import com.wmods.wppenhacer.xposed.core.components.FMessageWpp;
import com.wmods.wppenhacer.xposed.core.db.MessageHistory;
import com.wmods.wppenhacer.xposed.core.devkit.Unobfuscator;
import com.wmods.wppenhacer.xposed.features.customization.HideSeenView;
import com.wmods.wppenhacer.xposed.utils.ReflectionUtils;

import java.lang.reflect.Method;
import java.util.Objects;
import java.util.Set;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XSharedPreferences;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

public class HideSeen extends Feature {
// Media type constants (make it clearer what numbers mean)
private static final int MEDIA_VOICE_NOTE = 2;
private static final int MEDIA_VIEWONCE_VOICE = 82;
private static final int MEDIA_VIEWONCE_IMAGE = 42;
private static final int MEDIA_VIEWONCE_VIDEO = 43;

public HideSeen(ClassLoader loader, XSharedPreferences preferences) {
    super(loader, preferences);
}

@Override
public void doHook() throws Exception {
    // Resolve methods/classes via Unobfuscator once and log descriptors for debugging.
    Method sendReadReceiptJobMethod = Unobfuscator.loadHideViewSendReadJob(classLoader);
    Class<?> sendReadJobClass = XposedHelpers.findClass("com.whatsapp.jobqueue.job.SendReadReceiptJob", classLoader);
    log(Unobfuscator.getMethodDescriptor(sendReadReceiptJobMethod));

    Method hideViewInChatMethod = Unobfuscator.loadHideViewInChatMethod(classLoader);
    logDebug("Inside Chat", Unobfuscator.getMethodDescriptor(hideViewInChatMethod));

    Method receiptMethod = Unobfuscator.loadReceiptMethod(classLoader);
    logDebug(Unobfuscator.getMethodDescriptor(receiptMethod));

    Method receiptOutsideChatMethod = Unobfuscator.loadReceiptOutsideChat(classLoader);
    logDebug("Outside Chat", Unobfuscator.getMethodDescriptor(receiptOutsideChatMethod));

    Method loadSenderPlayedMethod = Unobfuscator.loadSenderPlayedMethod(classLoader);
    Method loadSenderPlayedBusinessMethod = Unobfuscator.loadSenderPlayedBusiness(classLoader);

    // Read preferences once (captured values used in hooks)
    final boolean ghostmode = WppCore.getPrivBoolean("ghostmode", false);
    final boolean prefHideRead = prefs.getBoolean("hideread", false);
    final boolean prefHideAudioSeen = prefs.getBoolean("hideaudioseen", false);
    final boolean prefHideOnceSeen = prefs.getBoolean("hideonceseen", false);
    final boolean prefHideReadGroup = prefs.getBoolean("hideread_group", false);
    final boolean prefHideStatusView = prefs.getBoolean("hidestatusview", false);

    hookSendReadReceiptJob(sendReadReceiptJobMethod, sendReadJobClass,
            ghostmode, prefHideRead, prefHideReadGroup, prefHideStatusView);

    hookReceiptMethod(receiptMethod, receiptOutsideChatMethod, hideViewInChatMethod,
            ghostmode, prefHideRead, prefHideReadGroup);

    hookSenderPlayed(loadSenderPlayedMethod, ghostmode, prefHideAudioSeen, prefHideOnceSeen);
    hookSenderPlayedBusiness(loadSenderPlayedBusinessMethod, ghostmode, prefHideAudioSeen, prefHideOnceSeen);
}

private void hookSendReadReceiptJob(Method sendReadReceiptJobMethod, Class<?> sendJobClass,
                                    boolean ghostmode, boolean hideread, boolean hidereadGroup, boolean hideStatusView) {
    XposedBridge.hookMethod(sendReadReceiptJobMethod, new XC_MethodHook() {
        @Override
        protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
            if (!sendJobClass.isInstance(param.thisObject)) return;

            Object srj = sendJobClass.cast(param.thisObject);

            // Safely extract fields
            String[] messageIds = (String[]) XposedHelpers.getObjectField(srj, "messageIds");
            if (messageIds == null || messageIds.length == 0) return;

            String firstMessage = messageIds[0];
            if (firstMessage != null && WppCore.getPrivBoolean(firstMessage + "_rpass", false)) {
                WppCore.removePrivKey(firstMessage + "_rpass");
                return;
            }

            String jid = (String) XposedHelpers.getObjectField(srj, "jid");
            if (jid == null) return;

            String number = WppCore.stripJID(jid);
            var privacy = CustomPrivacy.getJSON(number);

            boolean customHideRead = privacy.optBoolean("HideSeen", hideread);
            boolean shouldHide = false;

            if (WppCore.isGroup(jid)) {
                if (privacy.optBoolean("HideSeen", hidereadGroup) || ghostmode) {
                    param.setResult(null);
                    shouldHide = true;
                }
            } else if (jid.startsWith("status")) {
                String participant = (String) XposedHelpers.getObjectField(srj, "participant");
                boolean customHideStatusView = CustomPrivacy.getJSON(WppCore.stripJID(participant))
                        .optBoolean("HideViewStatus", hideStatusView);
                if (customHideStatusView || ghostmode) {
                    param.setResult(null);
                    // Not a message "seen" in message history, so don't mark shouldHide
                }
            } else if (customHideRead || ghostmode) {
                param.setResult(null);
                shouldHide = true;
            }

            if (shouldHide) {
                // Reuse Key constructor reflectively and update history & UI
                Class<?> keyClass = FMessageWpp.Key.TYPE;
                Constructor<?> keyCtor = keyClass.getConstructors()[0];

                for (String messageId : messageIds) {
                    // Record hide-seen for normal messages
                    MessageHistory.getInstance().insertHideSeenMessage(jid, messageId, MessageHistory.MessageType.MESSAGE_TYPE, false);

                    Object userJid = WppCore.createUserJid(jid);
                    Object key = keyCtor.newInstance(userJid, messageId, false);
                    FMessageWpp fmessage = new FMessageWpp(WppCore.getFMessageFromKey(key));
                    if (fmessage.isViewOnce()) {
                        MessageHistory.getInstance().insertHideSeenMessage(jid, messageId, MessageHistory.MessageType.VIEW_ONCE_TYPE, false);
                    }
                }
                HideSeenView.updateAllBubbleViews();
            }
        }
    });
}

private void hookReceiptMethod(Method receiptMethod, Method receiptOutsideChatMethod, Method hideViewInChatMethod,
                               boolean ghostmode, boolean hideread, boolean hidereadGroup) {
    XposedBridge.hookMethod(receiptMethod, new XC_MethodHook() {
        @Override
        protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
            // Only handle receipts triggered by chat view (not outside chat)
            if (ReflectionUtils.isCalledFromMethod(receiptOutsideChatMethod) || !ReflectionUtils.isCalledFromMethod(hideViewInChatMethod))
                return;

            // The original code checks param.args[4] equals "read"
            if (!Objects.equals("read", param.args[4])) return;

            String jid = WppCore.getCurrentRawJID();
            if (jid == null) return;

            String number = WppCore.stripJID(jid);
            var privacy = CustomPrivacy.getJSON(number);
            boolean customHideRead = privacy.optBoolean("HideSeen", hideread);

            if (WppCore.isGroup(jid)) {
                if (privacy.optBoolean("HideSeen", hidereadGroup) || ghostmode) {
                    param.args[4] = null;
                }
            } else if (customHideRead || ghostmode) {
                param.args[4] = null;
            }

            // If we suppressed the read receipt, update message history and UI
            if (param.args[4] == null) {
                Object key = ReflectionUtils.getArg(param.args, FMessageWpp.Key.TYPE, 0);
                if (key != null) {
                    FMessageWpp fmessage = new FMessageWpp(WppCore.getFMessageFromKey(key));
                    String messageId = fmessage.getKey().messageID;
                    MessageHistory.getInstance().insertHideSeenMessage(jid, messageId, MessageHistory.MessageType.MESSAGE_TYPE, false);
                    if (fmessage.isViewOnce()) {
                        MessageHistory.getInstance().insertHideSeenMessage(jid, messageId, MessageHistory.MessageType.VIEW_ONCE_TYPE, false);
                    }
                    HideSeenView.updateAllBubbleViews();
                }
            }
        }
    });
}

private void hookSenderPlayed(Method loadSenderPlayedMethod, boolean ghostmode, boolean hideAudioSeen, boolean hideOnceSeen) {
    XposedBridge.hookMethod(loadSenderPlayedMethod, new XC_MethodHook() {
        @Override
        protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
            if (param.args == null || param.args.length == 0) return;

            FMessageWpp fMessage = new FMessageWpp(param.args[0]);
            int mediaType = fMessage.getMediaType();

            boolean suppressed = false;
            if ((hideOnceSeen || ghostmode) && fMessage.isViewOnce()) {
                param.setResult(null);
                suppressed = true;
            } else if ((hideAudioSeen || ghostmode) && mediaType == MEDIA_VOICE_NOTE) {
                param.setResult(null);
                suppressed = true;
            }

            FMessageWpp.Key key = fMessage.getKey();
            String jid = key.remoteJid;
            String messageId = key.messageID;

            if (suppressed) {
                MessageHistory.getInstance().insertHideSeenMessage(WppCore.getRawString(jid), messageId, MessageHistory.MessageType.MESSAGE_TYPE, false);
            }

            // If view-once and not suppressed by preference, mark viewed
            if (fMessage.isViewOnce() && !hideOnceSeen && !ghostmode) {
                MessageHistory.getInstance().updateViewedMessage(WppCore.getRawString(jid), messageId, MessageHistory.MessageType.VIEW_ONCE_TYPE, true);
                MessageHistory.getInstance().updateViewedMessage(WppCore.getRawString(jid), messageId, MessageHistory.MessageType.MESSAGE_TYPE, true);
            }

            HideSeenView.updateAllBubbleViews();
        }
    });
}

@SuppressWarnings("unchecked")
private void hookSenderPlayedBusiness(Method loadSenderPlayedBusinessMethod, boolean ghostmode, boolean hideAudioSeen, boolean hideOnceSeen) {
    XposedBridge.hookMethod(loadSenderPlayedBusinessMethod, new XC_MethodHook() {
        @Override
        protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
            if (param.args == null || param.args.length == 0) return;

            Set<Object> set = (Set<Object>) param.args[0];
            if (set == null || set.isEmpty()) return;

            FMessageWpp fMessage = new FMessageWpp(set.iterator().next());
            int mediaType = fMessage.getMediaType();

            boolean suppressed = false;
            if ((hideOnceSeen || ghostmode) && fMessage.isViewOnce()) {
                param.setResult(null);
                suppressed = true;
            } else if ((hideAudioSeen || ghostmode) && mediaType == MEDIA_VOICE_NOTE) {
                param.setResult(null);
                suppressed = true;
            }

            FMessageWpp.Key key = fMessage.getKey();
            String jid = key.remoteJid;
            String messageId = key.messageID;

            if (suppressed) {
                MessageHistory.getInstance().insertHideSeenMessage(WppCore.getRawString(jid), messageId, MessageHistory.MessageType.MESSAGE_TYPE, false);
            }

            if (fMessage.isViewOnce() && !hideOnceSeen && !ghostmode) {
                MessageHistory.getInstance().updateViewedMessage(WppCore.getRawString(jid), messageId, MessageHistory.MessageType.VIEW_ONCE_TYPE, true);
                MessageHistory.getInstance().updateViewedMessage(WppCore.getRawString(jid), messageId, MessageHistory.MessageType.MESSAGE_TYPE, true);
            }

            HideSeenView.updateAllBubbleViews();
        }
    });
}

@NonNull
@Override
public String getPluginName() {
    return "Hide Seen";
}
   
