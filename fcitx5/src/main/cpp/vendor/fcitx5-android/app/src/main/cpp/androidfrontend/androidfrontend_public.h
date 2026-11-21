/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 * Modified for Kons, 2026: explicit desktop context identities, originating
 * callbacks and consumed-key replies replace Android UID/cache and JNI callbacks.
 */
#ifndef FCITX5_ANDROID_ANDROIDFRONTEND_PUBLIC_H
#define FCITX5_ANDROID_ANDROIDFRONTEND_PUBLIC_H

#include <cstdint>
#include <functional>
#include <optional>
#include <fcitx/text.h>
#include <fcitx/inputcontext.h>
#include <fcitx/candidateaction.h>
#include <fcitx-utils/key.h>
#include "../helper-types.h"

struct KonsContextToken {
    uint64_t contextId;
    uint64_t focusGeneration;
    bool operator==(const KonsContextToken &) const = default;
};

struct KonsCandidates {
    uint64_t revision = 0;
    bool paged = true;
    int offset = 0;
    std::vector<CandidateEntity> items;
    int cursorIndex = -1;
    bool hasPrev = false;
    bool hasNext = false;
    int total = 0;
    fcitx::CandidateLayoutHint layoutHint = fcitx::CandidateLayoutHint::NotSet;
    std::string auxiliary;
    std::vector<CandidateActionEntity> tabs;
};

struct KonsFrontendCallbacks {
    std::function<void(KonsContextToken, const std::string &, int)> commit;
    std::function<void(KonsContextToken, const fcitx::Text &)> preedit;
    std::function<void(KonsContextToken, int, unsigned int)> deleteSurrounding;
    std::function<void(KonsContextToken, const fcitx::Key &, bool, int)> forward;
    std::function<void(KonsContextToken, const KonsCandidates &)> candidates;
    std::function<void(KonsContextToken, const InputMethodStatus &)> inputMethod;
    std::function<void(KonsContextToken, const std::vector<ActionEntity> &)> status;
    std::function<void(KonsContextToken)> selector;
    std::function<void(const char *)> failure;
};

FCITX_ADDON_DECLARE_FUNCTION(AndroidFrontend, setCallbacks, void(const KonsFrontendCallbacks &))
FCITX_ADDON_DECLARE_FUNCTION(AndroidFrontend, createInputContext, void(KonsContextToken, const std::string &))
FCITX_ADDON_DECLARE_FUNCTION(AndroidFrontend, activateInputContext, void(KonsContextToken))
FCITX_ADDON_DECLARE_FUNCTION(AndroidFrontend, deactivateInputContext, void(KonsContextToken))
FCITX_ADDON_DECLARE_FUNCTION(AndroidFrontend, destroyInputContext, void(KonsContextToken))
FCITX_ADDON_DECLARE_FUNCTION(AndroidFrontend, clearInputContexts, void())
FCITX_ADDON_DECLARE_FUNCTION(AndroidFrontend, inputContext, InputContext *(KonsContextToken))
FCITX_ADDON_DECLARE_FUNCTION(AndroidFrontend, activeInputContext, InputContext *())
FCITX_ADDON_DECLARE_FUNCTION(AndroidFrontend, keyEvent, bool(const fcitx::Key &, bool, int))
FCITX_ADDON_DECLARE_FUNCTION(AndroidFrontend, resetInputContext, void())
FCITX_ADDON_DECLARE_FUNCTION(AndroidFrontend, repositionCursor, void(int))
FCITX_ADDON_DECLARE_FUNCTION(AndroidFrontend, setCapabilityFlags, void(uint64_t))
FCITX_ADDON_DECLARE_FUNCTION(AndroidFrontend, setCandidatePagingMode, void(int))
FCITX_ADDON_DECLARE_FUNCTION(AndroidFrontend, candidateSnapshot, KonsCandidates(int, int))
FCITX_ADDON_DECLARE_FUNCTION(AndroidFrontend, selectCandidate, bool(int))
FCITX_ADDON_DECLARE_FUNCTION(AndroidFrontend, getCandidateActions, std::vector<CandidateActionEntity>(int))
FCITX_ADDON_DECLARE_FUNCTION(AndroidFrontend, triggerCandidateAction, bool(int, int))
FCITX_ADDON_DECLARE_FUNCTION(AndroidFrontend, offsetCandidatePage, bool(int))
FCITX_ADDON_DECLARE_FUNCTION(AndroidFrontend, triggerCandidateListTabAction, bool(int))
FCITX_ADDON_DECLARE_FUNCTION(AndroidFrontend, suppressOutput, void(bool))

#endif // FCITX5_ANDROID_ANDROIDFRONTEND_PUBLIC_H
