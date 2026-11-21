/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 * Modified for Kons, 2026: explicit desktop lifecycle and generation-bound output.
 */
#ifndef FCITX5_ANDROID_ANDROIDFRONTEND_H
#define FCITX5_ANDROID_ANDROIDFRONTEND_H

#include <fcitx/instance.h>
#include <fcitx/addoninstance.h>
#include <fcitx/focusgroup.h>
#include <fcitx-config/configuration.h>
#include <memory>
#include <unordered_map>
#include <unordered_set>
#include "androidfrontend_public.h"

namespace fcitx {
class AndroidInputContext;
class AndroidFrontend : public AddonInstance {
public:
    explicit AndroidFrontend(Instance *instance);
    ~AndroidFrontend() override;
    Instance *instance() { return instance_; }
    void setCallbacks(const KonsFrontendCallbacks &callbacks);
    void createInputContext(KonsContextToken token, const std::string &appId);
    void activateInputContext(KonsContextToken token);
    void deactivateInputContext(KonsContextToken token);
    void destroyInputContext(KonsContextToken token);
    void clearInputContexts();
    InputContext *inputContext(KonsContextToken token) const;
    InputContext *activeInputContext() const;
    bool keyEvent(const Key &key, bool isRelease, int timestamp);
    void resetInputContext();
    void repositionCursor(int position);
    void setCapabilityFlags(uint64_t flags);
    void setCandidatePagingMode(int mode);
    KonsCandidates candidateSnapshot(int offset, int limit);
    bool selectCandidate(int index);
    std::vector<CandidateActionEntity> getCandidateActions(int index);
    bool triggerCandidateAction(int index, int actionId);
    bool offsetCandidatePage(int delta);
    bool triggerCandidateListTabAction(int id);
    void suppressOutput(bool suppress);
    bool deliverable(const AndroidInputContext *ic) const;
    const KonsFrontendCallbacks &callbacks() const { return callbacks_; }
    template<typename Operation>
    void protect(Operation &&operation) noexcept {
        try { operation(); }
        catch (const ConfigValidationError &) {
            try { if (callbacks_.failure) callbacks_.failure("invalid-config"); } catch (...) {}
        } catch (...) {
            try { if (callbacks_.failure) callbacks_.failure("unavailable"); } catch (...) {}
        }
    }

private:
    FCITX_ADDON_EXPORT_FUNCTION(AndroidFrontend, setCallbacks);
    FCITX_ADDON_EXPORT_FUNCTION(AndroidFrontend, createInputContext);
    FCITX_ADDON_EXPORT_FUNCTION(AndroidFrontend, activateInputContext);
    FCITX_ADDON_EXPORT_FUNCTION(AndroidFrontend, deactivateInputContext);
    FCITX_ADDON_EXPORT_FUNCTION(AndroidFrontend, destroyInputContext);
    FCITX_ADDON_EXPORT_FUNCTION(AndroidFrontend, clearInputContexts);
    FCITX_ADDON_EXPORT_FUNCTION(AndroidFrontend, inputContext);
    FCITX_ADDON_EXPORT_FUNCTION(AndroidFrontend, activeInputContext);
    FCITX_ADDON_EXPORT_FUNCTION(AndroidFrontend, keyEvent);
    FCITX_ADDON_EXPORT_FUNCTION(AndroidFrontend, resetInputContext);
    FCITX_ADDON_EXPORT_FUNCTION(AndroidFrontend, repositionCursor);
    FCITX_ADDON_EXPORT_FUNCTION(AndroidFrontend, setCapabilityFlags);
    FCITX_ADDON_EXPORT_FUNCTION(AndroidFrontend, setCandidatePagingMode);
    FCITX_ADDON_EXPORT_FUNCTION(AndroidFrontend, candidateSnapshot);
    FCITX_ADDON_EXPORT_FUNCTION(AndroidFrontend, selectCandidate);
    FCITX_ADDON_EXPORT_FUNCTION(AndroidFrontend, getCandidateActions);
    FCITX_ADDON_EXPORT_FUNCTION(AndroidFrontend, triggerCandidateAction);
    FCITX_ADDON_EXPORT_FUNCTION(AndroidFrontend, offsetCandidatePage);
    FCITX_ADDON_EXPORT_FUNCTION(AndroidFrontend, triggerCandidateListTabAction);
    FCITX_ADDON_EXPORT_FUNCTION(AndroidFrontend, suppressOutput);

    struct Context {
        std::string appId;
        uint64_t generation;
        std::unique_ptr<AndroidInputContext> ic;
    };
    void retire(Context &context);
    Instance *instance_;
    FocusGroup focusGroup_;
    SimpleAction selectorAction_;
    SimpleAction quickPhraseAction_;
    SimpleAction unicodeAction_;
    AndroidInputContext *activeIC_ = nullptr;
    std::unordered_map<uint64_t, Context> contexts_;
    std::unordered_set<uint64_t> usedContextIds_;
    std::vector<std::unique_ptr<HandlerTableEntry<EventHandler>>> eventHandlers_;
    KonsFrontendCallbacks callbacks_;
    bool callbacksBound_ = false;
    bool suppress_ = false;
};
} // namespace fcitx
#endif // FCITX5_ANDROID_ANDROIDFRONTEND_H
