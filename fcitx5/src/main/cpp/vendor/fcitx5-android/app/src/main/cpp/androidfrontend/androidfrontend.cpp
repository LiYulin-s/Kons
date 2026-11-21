/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 * Modified for Kons, 2026: retain upstream candidate/filter/action control while
 * replacing UID LRU/JNI callbacks with explicit generation-bound desktop sessions.
 */
#include <algorithm>
#include <limits>
#include <stdexcept>
#include <fcitx/addonfactory.h>
#include <fcitx/addonmanager.h>
#include <fcitx/candidatelist.h>
#include <fcitx/inputcontextmanager.h>
#include <fcitx/inputmethodengine.h>
#include <fcitx/inputpanel.h>
#include <fcitx/statusarea.h>
#include <fcitx/userinterfacemanager.h>
#include <fcitx-utils/event.h>
#include <fcitx-utils/utf8.h>
#include <quickphrase_public.h>
#include <unicode_public.h>

#include "androidfrontend.h"
PagedCandidateEntity PagedCandidateEntity::Empty;

namespace fcitx {

class AndroidInputContext : public InputContextV2 {
public:
    AndroidInputContext(AndroidFrontend *frontend, KonsContextToken token, const std::string &appId)
        : InputContextV2(frontend->instance()->inputContextManager(), appId),
          frontend_(frontend), token_(token) { created(); }
    ~AndroidInputContext() override { destroy(); }
    const char *frontend() const override { return "androidfrontend"; }
    KonsContextToken token() const { return token_; }
    bool paged = true;
    uint64_t revision = 0;

    void commitStringImpl(const std::string &text) override {
        frontend_->protect([&] {
            if (deliverable() && frontend_->callbacks().commit)
                frontend_->callbacks().commit(token_, text, -1);
        });
    }
    void commitStringWithCursorImpl(const std::string &text, size_t cursor) override {
        frontend_->protect([&] {
            if (cursor > static_cast<size_t>(std::numeric_limits<int>::max()))
                throw std::out_of_range("Commit cursor exceeds protocol range");
            if (deliverable() && frontend_->callbacks().commit)
                frontend_->callbacks().commit(token_, text, static_cast<int>(cursor));
        });
    }
    void forwardKeyImpl(const ForwardKeyEvent &event) override {
        frontend_->protect([&] {
            if (deliverable() && frontend_->callbacks().forward)
                frontend_->callbacks().forward(token_, event.rawKey(), event.isRelease(), event.time());
        });
    }
    void deleteSurroundingTextImpl(int offset, unsigned int size) override {
        frontend_->protect([&] {
            if (deliverable() && frontend_->callbacks().deleteSurrounding)
                frontend_->callbacks().deleteSurrounding(token_, offset, size);
        });
    }
    void updatePreeditImpl() override {
        frontend_->protect([&] {
            if (deliverable() && frontend_->callbacks().preedit)
                frontend_->callbacks().preedit(token_, filterText(inputPanel().clientPreedit()));
        });
    }
    void finishDisplayedPreedit() {
        const auto text = filterText(inputPanel().clientPreedit()).toString();
        frontend_->resetInputContext();
        // Already output-filtered: complete exactly what the client displayed,
        // not the first candidate or a second application of the output filter.
        if (!text.empty()) commitStringImpl(text);
    }
    void updateCandidates() {
        frontend_->protect([&] {
            if (!deliverable()) return;
            if (revision == static_cast<uint64_t>(std::numeric_limits<int64_t>::max()))
                throw std::overflow_error("Candidate revision exhausted");
            ++revision;
            const auto &list = inputPanel().candidateList();
            if (frontend_->callbacks().candidates)
                frontend_->callbacks().candidates(token_, snapshot(0, paged && list ? list->size() : 16));
        });
    }

    KonsCandidates snapshot(int offset, int limit) {
        KonsCandidates result;
        result.revision = revision;
        result.paged = paged;
        result.offset = offset;
        const auto &ip = inputPanel();
        const auto &auxiliary = ip.empty() ? ip.overlayMessage() : ip.auxUp();
        result.auxiliary = filterText(auxiliary).toString();
        const auto down = filterText(ip.auxDown()).toString();
        if (!down.empty()) {
            if (!result.auxiliary.empty()) result.auxiliary += '\n';
            result.auxiliary += down;
        }
        const auto &list = ip.candidateList();
        if (!list) return result;
        result.layoutHint = list->layoutHint();
        if (const auto tabbed = list->toTabbed()) {
            for (const auto &action : tabbed->tabActions()) result.tabs.emplace_back(action);
        }
        const auto bulk = !paged ? list->toBulk() : nullptr;
        result.total = bulk ? bulk->totalSize() : list->size();
        result.cursorIndex = bulk ? (list->toBulkCursor() ? list->toBulkCursor()->globalCursorIndex() : -1)
                                  : list->cursorIndex();
        if (paged) {
            if (const auto pageable = list->toPageable()) {
                result.hasPrev = pageable->hasPrev();
                result.hasNext = pageable->hasNext();
            }
        } else {
            result.hasPrev = offset > 0;
            result.hasNext = result.total < 0 || static_cast<int64_t>(offset) + limit < result.total;
        }
        const int end = result.total < 0 ? offset + limit : std::min(result.total, offset + limit);
        result.items.reserve(std::max(0, end - offset));
        for (int index = offset; index < end; ++index) {
            try {
                const auto &candidate = bulk ? bulk->candidateFromAll(index) : list->candidate(index);
                result.items.emplace_back(bulk ? "" : filterText(list->label(index)).toString(),
                    filterText(candidate.text()).toString(), filterText(candidate.comment()).toString(),
                    candidate.spaceBetweenComment());
            } catch (const std::invalid_argument &) {
                // Unknown-size bulk lists discover their end by candidateFromAll.
                if (!bulk || result.total >= 0) throw;
                result.total = index;
                result.hasNext = false;
                break;
            }
        }
        return result;
    }

    bool selectCandidate(int index) {
        try { candidate(index).select(this); }
        catch (const std::invalid_argument &) { return false; }
        return true;
    }
    std::vector<CandidateActionEntity> getCandidateActions(int index) {
        std::vector<CandidateActionEntity> result;
        const auto &list = inputPanel().candidateList();
        if (!list) throw std::invalid_argument("Candidate list is empty");
        const auto &word = candidate(index);
        if (const auto actionable = list->toActionable()) {
            for (const auto &action : actionable->candidateActions(word)) result.emplace_back(action);
        }
        return result;
    }
    bool triggerCandidateAction(int index, int actionId) {
        const auto &list = inputPanel().candidateList();
        if (!list) return false;
        const auto actionable = list->toActionable();
        if (!actionable) return false;
        const auto &word = candidate(index);
        const auto actions = actionable->candidateActions(word);
        const auto found = std::find_if(actions.begin(), actions.end(), [actionId](const auto &a) {
            return a.id() == actionId && !a.isSeparator();
        });
        if (found == actions.end()) return false;
        actionable->triggerAction(word, actionId);
        updateUserInterface(UserInterfaceComponent::InputPanel);
        return true;
    }
    bool triggerTabAction(int id) {
        const auto &list = inputPanel().candidateList();
        if (!list || !list->toTabbed()) return false;
        const auto tabbed = list->toTabbed();
        const auto actions = tabbed->tabActions();
        const auto found = std::find_if(actions.begin(), actions.end(), [id](const auto &a) {
            return a.id() == id && !a.isSeparator();
        });
        if (found == actions.end()) return false;
        tabbed->triggerTabAction(id);
        updateUserInterface(UserInterfaceComponent::InputPanel);
        return true;
    }
    bool offsetCandidatePage(int delta) {
        const auto &list = inputPanel().candidateList();
        if (!list || !list->toPageable()) return false;
        const auto pageable = list->toPageable();
        if (delta == 1 && pageable->hasNext()) pageable->next();
        else if (delta == -1 && pageable->hasPrev()) pageable->prev();
        else return false;
        updateUserInterface(UserInterfaceComponent::InputPanel);
        return true;
    }
private:
    bool deliverable() const { return frontend_->deliverable(this); }
    Text filterText(const Text &text) { return frontend_->instance()->outputFilter(this, text); }
    const CandidateWord &candidate(int index) {
        if (index < 0) throw std::invalid_argument("Negative candidate index");
        const auto &list = inputPanel().candidateList();
        if (!list) throw std::invalid_argument("Candidate list is empty");
        if (!paged) {
            if (const auto bulk = list->toBulk()) return bulk->candidateFromAll(index);
        }
        if (index >= list->size()) throw std::invalid_argument("Candidate index is out of range");
        return list->candidate(index);
    }
    AndroidFrontend *frontend_;
    const KonsContextToken token_;
};

AndroidFrontend::AndroidFrontend(Instance *instance)
    : instance_(instance), focusGroup_("kons", instance->inputContextManager()) {
    selectorAction_.setShortText("Input method");
    selectorAction_.setIcon("input-keyboard");
    selectorAction_.connect<SimpleAction::Activated>([this](InputContext *context) {
        protect([&] {
            auto *ic = dynamic_cast<AndroidInputContext *>(context);
            if (deliverable(ic) && callbacks_.selector) callbacks_.selector(ic->token());
        });
    });
    instance_->userInterfaceManager().registerAction("kons-input-method-selector", &selectorAction_);
    // Directly adapted from native-lib.cpp's triggerQuickPhrase/triggerUnicode
    // at the same pinned Android commit; expose real native action IDs to OSK.
    quickPhraseAction_.setShortText("Quick phrase");
    quickPhraseAction_.setIcon("kons-quickphrase");
    quickPhraseAction_.connect<SimpleAction::Activated>([this](InputContext *context) {
        protect([&] {
            auto *ic = dynamic_cast<AndroidInputContext *>(context);
            if (!deliverable(ic)) return;
            auto *quickphrase = instance_->addonManager().addon("quickphrase");
            if (!quickphrase) throw std::runtime_error("Quick phrase addon is unavailable");
            ic->finishDisplayedPreedit();
            quickphrase->call<IQuickPhrase::trigger>(ic, "", "", "", "", Key{FcitxKey_None});
        });
    });
    unicodeAction_.setShortText("Unicode");
    unicodeAction_.setIcon("kons-unicode");
    unicodeAction_.connect<SimpleAction::Activated>([this](InputContext *context) {
        protect([&] {
            auto *ic = dynamic_cast<AndroidInputContext *>(context);
            if (!deliverable(ic)) return;
            auto *unicode = instance_->addonManager().addon("unicode");
            if (!unicode) throw std::runtime_error("Unicode addon is unavailable");
            ic->finishDisplayedPreedit();
            unicode->call<IUnicode::trigger>(ic);
        });
    });
    instance_->userInterfaceManager().registerAction("kons-quickphrase", &quickPhraseAction_);
    instance_->userInterfaceManager().registerAction("kons-unicode", &unicodeAction_);
    eventHandlers_.emplace_back(instance_->watchEvent(
        EventType::InputContextInputMethodActivated, EventWatcherPhase::Default,
        [this](Event &event) {
            protect([&] {
            auto *ic = dynamic_cast<AndroidInputContext *>(static_cast<InputMethodActivatedEvent &>(event).inputContext());
            if (!deliverable(ic) || !callbacks_.inputMethod) return;
            const auto entry = instance_->inputMethodEntry(ic);
            auto *engine = instance_->inputMethodEngine(ic);
            if (entry && engine) callbacks_.inputMethod(ic->token(), InputMethodStatus(entry, engine, ic));
            });
        }));
    eventHandlers_.emplace_back(instance_->watchEvent(
        EventType::InputContextFlushUI, EventWatcherPhase::Default,
        [this](Event &event) {
            protect([&] {
            auto &flush = static_cast<InputContextFlushUIEvent &>(event);
            auto *ic = dynamic_cast<AndroidInputContext *>(flush.inputContext());
            if (!deliverable(ic)) return;
            if (flush.component() == UserInterfaceComponent::InputPanel) ic->updateCandidates();
            else if (flush.component() == UserInterfaceComponent::StatusArea && callbacks_.status) {
                std::vector<ActionEntity> actions;
                for (const auto group : {StatusGroup::BeforeInputMethod, StatusGroup::InputMethod, StatusGroup::AfterInputMethod}) {
                    for (auto action : ic->statusArea().actions(group)) actions.emplace_back(action, ic);
                }
                callbacks_.status(ic->token(), actions);
            }
            });
        }));
}

AndroidFrontend::~AndroidFrontend() {
    suppress_ = true;
    activeIC_ = nullptr;
    eventHandlers_.clear();
    contexts_.clear();
    instance_->userInterfaceManager().unregisterAction(&selectorAction_);
    instance_->userInterfaceManager().unregisterAction(&quickPhraseAction_);
    instance_->userInterfaceManager().unregisterAction(&unicodeAction_);
}

void AndroidFrontend::setCallbacks(const KonsFrontendCallbacks &callbacks) {
    if (callbacksBound_) throw std::logic_error("Frontend callback already bound");
    callbacks_ = callbacks;
    callbacksBound_ = true;
}

bool AndroidFrontend::deliverable(const AndroidInputContext *ic) const {
    return ic && ic == activeIC_ && !suppress_ && callbacksBound_ && ic->hasFocus();
}

void AndroidFrontend::createInputContext(KonsContextToken token, const std::string &appId) {
    if (!token.contextId || usedContextIds_.contains(token.contextId))
        throw std::invalid_argument("Context ID is not fresh");
    Context context{appId, token.focusGeneration,
        std::make_unique<AndroidInputContext>(this, token, appId)};
    context.ic->setFocusGroup(&focusGroup_);
    contexts_.emplace(token.contextId, std::move(context));
    usedContextIds_.insert(token.contextId);
}

void AndroidFrontend::retire(Context &context) {
    const bool previous = suppress_;
    suppress_ = true;
    if (activeIC_ == context.ic.get()) activeIC_ = nullptr;
    if (context.ic) {
        context.ic->reset();
        context.ic->inputPanel().reset();
        context.ic->focusOut();
        instance_->flushUI();
    }
    suppress_ = previous;
}

void AndroidFrontend::activateInputContext(KonsContextToken token) {
    auto &context = contexts_.at(token.contextId);
    if (token.focusGeneration < context.generation)
        throw std::invalid_argument("Stale context generation");
    if (activeIC_) {
        auto &old = contexts_.at(activeIC_->token().contextId);
        retire(old);
    }
    if (!context.ic || context.ic->token().focusGeneration != token.focusGeneration) {
        retire(context);
        // An IC belongs to one immutable generation. Destroying it cancels the
        // engines' trackable references instead of retargeting asynchronous work.
        context.ic = std::make_unique<AndroidInputContext>(this, token, context.appId);
        context.ic->setFocusGroup(&focusGroup_);
    }
    context.generation = token.focusGeneration;
    activeIC_ = context.ic.get();
    activeIC_->statusArea().addAction(StatusGroup::BeforeInputMethod, &selectorAction_);
    activeIC_->statusArea().addAction(StatusGroup::BeforeInputMethod, &quickPhraseAction_);
    activeIC_->statusArea().addAction(StatusGroup::BeforeInputMethod, &unicodeAction_);
    activeIC_->focusIn();
}

void AndroidFrontend::deactivateInputContext(KonsContextToken token) {
    auto &context = contexts_.at(token.contextId);
    retire(context);
    context.generation = token.focusGeneration;
    context.ic.reset();
}

void AndroidFrontend::destroyInputContext(KonsContextToken token) {
    auto found = contexts_.find(token.contextId);
    if (found == contexts_.end()) return;
    retire(found->second);
    contexts_.erase(found);
}

void AndroidFrontend::clearInputContexts() {
    suppress_ = true;
    activeIC_ = nullptr;
    contexts_.clear();
}

InputContext *AndroidFrontend::inputContext(KonsContextToken token) const {
    const auto found = contexts_.find(token.contextId);
    if (found == contexts_.end() || !found->second.ic ||
        found->second.ic->token().focusGeneration != token.focusGeneration) return nullptr;
    return found->second.ic.get();
}

InputContext *AndroidFrontend::activeInputContext() const { return activeIC_; }

bool AndroidFrontend::keyEvent(const Key &key, bool isRelease, int timestamp) {
    if (!activeIC_) return false;
    KeyEvent event(activeIC_, key, isRelease, timestamp);
    activeIC_->keyEvent(event);
    // Unaccepted original keys are *only* acknowledged, never forwarded here.
    return event.accepted();
}

void AndroidFrontend::resetInputContext() {
    if (!activeIC_) return;
    const bool previous = suppress_;
    suppress_ = true;
    try {
        activeIC_->reset();
        activeIC_->inputPanel().reset();
        instance_->flushUI();
    } catch (...) { suppress_ = previous; throw; }
    suppress_ = previous;
    activeIC_->updatePreeditImpl();
    activeIC_->updateCandidates();
}

void AndroidFrontend::repositionCursor(int position) {
    if (!activeIC_) throw std::invalid_argument("No active context");
    const auto &text = activeIC_->inputPanel().clientPreedit();
    const auto value = text.toString();
    if (position < 0 || position > static_cast<int>(utf8::length(value)))
        throw std::invalid_argument("Preedit cursor out of range");
    InvokeActionEvent event(InvokeActionEvent::Action::LeftClick, position, activeIC_);
    activeIC_->invokeAction(event);
}

void AndroidFrontend::setCapabilityFlags(uint64_t flags) {
    if (activeIC_) activeIC_->setCapabilityFlags(CapabilityFlags(flags).unset(CapabilityFlag::ClientUnfocusCommit));
}
void AndroidFrontend::setCandidatePagingMode(int mode) {
    if (!activeIC_) throw std::invalid_argument("No active context");
    activeIC_->paged = mode != 0;
    activeIC_->updateCandidates();
}
KonsCandidates AndroidFrontend::candidateSnapshot(int offset, int limit) {
    if (!activeIC_) throw std::invalid_argument("No active context");
    return activeIC_->snapshot(offset, limit);
}
bool AndroidFrontend::selectCandidate(int index) { return activeIC_ && activeIC_->selectCandidate(index); }
std::vector<CandidateActionEntity> AndroidFrontend::getCandidateActions(int index) {
    if (!activeIC_) throw std::invalid_argument("No active context");
    return activeIC_->getCandidateActions(index);
}
bool AndroidFrontend::triggerCandidateAction(int index, int actionId) {
    return activeIC_ && activeIC_->triggerCandidateAction(index, actionId);
}
bool AndroidFrontend::offsetCandidatePage(int delta) { return activeIC_ && activeIC_->offsetCandidatePage(delta); }
bool AndroidFrontend::triggerCandidateListTabAction(int id) { return activeIC_ && activeIC_->triggerTabAction(id); }
void AndroidFrontend::suppressOutput(bool suppress) { suppress_ = suppress; }

class AndroidFrontendFactory : public AddonFactory {
public:
    AddonInstance *create(AddonManager *manager) override { return new AndroidFrontend(manager->instance()); }
};
} // namespace fcitx
FCITX_ADDON_FACTORY(fcitx::AndroidFrontendFactory)
