package hu.due.rewear.service;

import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.dao.ShiftHandoverDao;
import hu.due.rewear.dao.ShiftHandoverDao.ShiftFigures;
import hu.due.rewear.dao.UserDao;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.i18n.UserFacingException;
import hu.due.rewear.model.AppModule;
import hu.due.rewear.model.AppNotification;
import hu.due.rewear.model.HandoverIssue;
import hu.due.rewear.model.RoleCode;
import hu.due.rewear.model.RotaShift.ShiftCode;
import hu.due.rewear.model.ShiftHandover;
import hu.due.rewear.model.User;
import hu.due.rewear.util.BusinessClock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * What one shift hands to the next, and what happens to the things it could not finish.
 *
 * <p>This is the smallest feature in the roadmap and the best specified. A published template asks for six
 * fields written in ten minutes before the outgoing supervisor leaves: the shift's figures, open issues each
 * with an owner and a date, equipment, staffing, safety, and one sentence on the single thing the next
 * supervisor must do before the line starts. Four of those six are not figures at all, which is why an
 * application that offers a shift report and calls it a handover has covered one field of six.
 *
 * <p>Three rules are built in rather than left to habit. The figures are <em>frozen</em> at close, because a
 * handover is a document of what was said at that moment and recomputing it a week later would rewrite it.
 * The record belongs to shift close rather than shift open, so the incoming supervisor's first screen is the
 * last shift rather than today so far. And an issue nobody has closed within forty-eight hours goes up a tier
 * by itself, so that the person who raised it does not have to keep pushing it.
 */
public final class ShiftHandoverService {
    private static final Logger LOG = LoggerFactory.getLogger(ShiftHandoverService.class);
    private static final String VIEW = AppModule.HANDOVER.viewKey();
    public static final String HANDOVER_TARGET_PREFIX = VIEW + "/";
    private static final int FIELD_LIMIT = 2000;
    private static final int MUST_KNOW_LIMIT = 300;

    /** A work day and the shift on it: the pair that identifies one handover. */
    public record ShiftSlot(LocalDate workDay, ShiftCode shift) { }

    /** An issue being handed over, before it has an id. */
    public record NewIssue(String summary, long ownerId, LocalDate dueOn) { }

    /** The six fields, as they are written. The figures are not here: they are measured, not typed. */
    public record NewHandover(
            LocalDate workDay,
            ShiftCode shift,
            String equipmentStatus,
            String staffingNotes,
            String safetyItems,
            String mustKnow,
            List<NewIssue> issues) { }

    private final DatabaseManager db;
    private final SessionContext session;
    private final ShiftHandoverDao handovers;
    private final UserDao users;
    private final NotificationService notifications;
    private final RoleModuleService modules;

    public ShiftHandoverService(DatabaseManager db, SessionContext session, ShiftHandoverDao handovers,
                                UserDao users, NotificationService notifications, RoleModuleService modules) {
        this.db = db;
        this.session = session;
        this.handovers = handovers;
        this.users = users;
        this.notifications = notifications;
        this.modules = modules;
    }

    // ---------------------------------------------------------------- writing one

    /**
     * The shift somebody is in, at whatever hour they sit down to write it up. Before six in the morning
     * that is the night shift of the day before, which is the one case a date picker gets wrong every time.
     */
    public static ShiftSlot currentSlot(LocalDateTime now) {
        int minute = now.getHour() * 60 + now.getMinute();
        if (minute < 6 * 60) {
            return new ShiftSlot(now.toLocalDate().minusDays(1), ShiftCode.NIGHT);
        }
        if (minute < 14 * 60) {
            return new ShiftSlot(now.toLocalDate(), ShiftCode.MORNING);
        }
        if (minute < 22 * 60) {
            return new ShiftSlot(now.toLocalDate(), ShiftCode.AFTERNOON);
        }
        return new ShiftSlot(now.toLocalDate(), ShiftCode.NIGHT);
    }

    /**
     * The shift before a given one, which is the shift a handover is already owed for.
     *
     * <p>Written as a minute before the given shift began rather than as a case for each code, so that the
     * rule for which day a night shift belongs to is stated in exactly one place.
     */
    public static ShiftSlot previousSlot(ShiftSlot slot) {
        return currentSlot(window(slot)[0].minusMinutes(1));
    }

    /** The window a shift covers, with the night shift running into the next morning. */
    public static LocalDateTime[] window(ShiftSlot slot) {
        LocalDateTime from = slot.workDay().atStartOfDay().plusMinutes(slot.shift().defaultStart());
        int span = slot.shift().defaultEnd() - slot.shift().defaultStart();
        if (span <= 0) {
            span += 24 * 60;
        }
        return new LocalDateTime[]{from, from.plusMinutes(span)};
    }

    /** What would be frozen into the handover if it were written now, so the form can show it first. */
    public ShiftFigures figuresFor(ShiftSlot slot) {
        requireSupervisor();
        LocalDateTime[] window = window(slot);
        return handovers.figuresBetween(window[0], window[1]);
    }

    /**
     * Writes the handover and freezes the shift's figures into it.
     *
     * <p>Every written field is required. "Nothing to report" is an answer somebody has to give: a blank
     * field is exactly what the record exists to prevent, and it costs one word to fill in.
     */
    public long submit(NewHandover input) {
        User actor = requireSupervisor();
        if (input == null || input.workDay() == null || input.shift() == null) {
            throw UserFacingException.invalidInput("error.handover.shift_required", "Say which shift this is.");
        }
        if (input.shift() == ShiftCode.OFF) {
            throw UserFacingException.invalidInput("error.handover.day_off", "A day off has nothing to hand over.");
        }
        LocalDateTime now = BusinessClock.now();
        LocalDateTime[] window = window(new ShiftSlot(input.workDay(), input.shift()));
        if (now.isBefore(window[1])) {
            throw UserFacingException.invalidInput("handover.before_close",
                    I18nManager.getInstance().t("handover.before_close"));
        }
        String equipment = required(input.equipmentStatus(), "the state of the equipment", FIELD_LIMIT);
        String staffing = required(input.staffingNotes(), "who was in and who was not", FIELD_LIMIT);
        String safety = required(input.safetyItems(), "anything about safety", FIELD_LIMIT);
        String mustKnow = required(input.mustKnow(),
                "the one thing the next shift has to do before the line starts", MUST_KNOW_LIMIT);
        if (handovers.find(input.workDay(), input.shift()).isPresent()) {
            throw UserFacingException.invalidState("error.handover.already_handed_over",
                    "That shift has already been handed over.");
        }
        List<NewIssue> issues = input.issues() == null ? List.of() : input.issues();
        for (NewIssue issue : issues) {
            required(issue.summary(), "what the issue is", FIELD_LIMIT);
            User owner = users.findById(issue.ownerId())
                    .orElseThrow(() -> UserFacingException.invalidInput("handover.owner_required",
                            "Give every issue an owner by name."));
            if (!owner.active()) {
                throw UserFacingException.invalidInput("error.handover.owner_inactive",
                        "An issue cannot be left with somebody who has left.");
            }
            if (issue.dueOn() == null || issue.dueOn().isBefore(input.workDay())) {
                throw UserFacingException.invalidInput("error.handover.due_date_required",
                        "Give every issue a date it is wanted by.");
            }
        }

        ShiftSlot incoming = currentSlot(window[1]);
        List<Long> eligible = users.findAll().stream()
                .filter(user -> user.active() && user.id() != actor.id() && user.roleCode().runsProduction()
                        && modules.isModuleEnabled(user.roleCode(), AppModule.HANDOVER))
                .map(User::id)
                .toList();
        I18nManager i18n = I18nManager.getInstance();
        String title = i18n.t("handover.sign_notification_title", input.workDay(),
                i18n.t("rota.shift." + input.shift().name()));
        String message = i18n.t("handover.sign_notification_message", actor.displayName(), mustKnow);

        long id = db.executeInImmediateTransaction(conn -> {
            ShiftFigures figures = handovers.figuresBetween(conn, window[0], window[1]);
            long handoverId = handovers.insert(conn, input.workDay(), input.shift(), actor.id(),
                    equipment, staffing, safety, mustKnow, figures, now);
            for (NewIssue issue : issues) {
                handovers.insertIssue(conn, handoverId, issue.summary().strip(), issue.ownerId(),
                        issue.dueOn(), now);
            }
            var scheduled = handovers.scheduledUsers(conn, incoming.workDay(), incoming.shift());
            var incomingSupervisors = eligible.stream().filter(scheduled::contains).toList();
            var recipients = incomingSupervisors.isEmpty() ? eligible : incomingSupervisors;
            for (Long recipient : recipients) {
                notifications.record(conn, recipient, AppNotification.CAT_SYSTEM, title, message, targetFor(handoverId));
            }
            return handoverId;
        });
        notifications.publishCommitted();
        LOG.info("Shift handover {} written by {} for {} {}", id, actor.username(), input.workDay(),
                input.shift());
        return id;
    }

    public static String targetFor(long handoverId) {
        return HANDOVER_TARGET_PREFIX + handoverId;
    }

    /** Records a different supervisor's authenticated sign-off. */
    public void acknowledge(long handoverId) {
        User actor = requireSupervisor();
        if (!modules.isModuleEnabled(actor.roleCode(), AppModule.HANDOVER)) {
            throw UserFacingException.invalidState("handover.sign_access",
                    I18nManager.getInstance().t("handover.sign_access"));
        }
        ShiftHandover sheet = handovers.findById(handoverId)
                .orElseThrow(() -> UserFacingException.invalidInput("handover.none",
                        I18nManager.getInstance().t("handover.none")));
        if (sheet.outgoingBy() == actor.id()) {
            throw UserFacingException.invalidState("handover.sign_other_supervisor",
                    I18nManager.getInstance().t("handover.sign_other_supervisor"));
        }
        LocalDateTime now = BusinessClock.now();
        db.runInTransaction(conn -> {
            if (handovers.acknowledge(conn, handoverId, actor.id(), now) != 1) {
                throw UserFacingException.invalidState("handover.sign_already_signed",
                        I18nManager.getInstance().t("handover.sign_already_signed"));
            }
        });
    }

    // ---------------------------------------------------------------- issues

    /**
     * Adds an issue to a handover that is already written, because somebody always remembers one more on
     * the way out. The forty-eight hours run from now rather than from the shift it belongs to.
     */
    public long addIssue(long handoverId, NewIssue issue) {
        requireSupervisor();
        ShiftHandover handover = handovers.findById(handoverId)
                .orElseThrow(() -> UserFacingException.invalidInput("handover.none", "No such handover."));
        String summary = required(issue == null ? null : issue.summary(), "what the issue is", FIELD_LIMIT);
        User owner = users.findById(issue.ownerId())
                .orElseThrow(() -> UserFacingException.invalidInput("handover.owner_required",
                        "Give every issue an owner by name."));
        if (!owner.active()) {
            throw UserFacingException.invalidInput("error.handover.owner_inactive",
                    "An issue cannot be left with somebody who has left.");
        }
        if (issue.dueOn() == null || issue.dueOn().isBefore(handover.workDay())) {
            throw UserFacingException.invalidInput("error.handover.due_date_required",
                    "Give every issue a date it is wanted by.");
        }
        LocalDateTime now = BusinessClock.now();
        return db.executeInTransaction(conn ->
                handovers.insertIssue(conn, handoverId, summary, issue.ownerId(), issue.dueOn(), now));
    }

    public void resolveIssue(long issueId, String resolution) {
        User actor = requireSupervisor();
        String outcome = required(resolution, "what was done about it", FIELD_LIMIT);
        LocalDateTime now = BusinessClock.now();
        db.runInTransaction(conn -> {
            if (handovers.resolveIssue(conn, issueId, actor.id(), outcome, now) != 1) {
                throw UserFacingException.invalidState("error.handover.issue_closed", "That issue is already closed.");
            }
        });
    }

    /**
     * Passes up every issue that has been open for more than forty-eight hours.
     *
     * <p>Automatic on purpose. The point of the rule is that the person who raised an issue does not have to
     * keep pushing it, so this runs when the application starts and whenever the screen is read, rather than
     * waiting for somebody to press a button they would have to remember.
     *
     * <p>It takes no actor: nobody is logged in when the application starts, and an escalation is the
     * record's own doing rather than anybody's decision.
     *
     * @return how many issues went up
     */
    public int escalateStaleIssues() {
        LocalDateTime now = BusinessClock.now();
        List<HandoverIssue> stale = handovers.findOpenIssues().stream()
                .filter(issue -> issue.dueForEscalation(now))
                .toList();
        if (stale.isEmpty()) {
            return 0;
        }
        int escalated = db.executeInImmediateTransaction(conn -> {
            var supervisors = users.findAll(conn).stream()
                    .filter(user -> user.active()
                            && (user.roleCode() == RoleCode.PRODUCTION_LEAD || user.roleCode() == RoleCode.MANAGER))
                    .sorted(Comparator.comparingInt(user -> user.roleCode() == RoleCode.PRODUCTION_LEAD ? 0 : 1))
                    .toList();
            int count = 0;
            for (HandoverIssue issue : stale) {
                var recipients = supervisors.stream().filter(user -> user.id() != issue.ownerId()).toList();
                Long tier = recipients.stream().map(User::id).findFirst().orElse(null);
                if (handovers.markEscalated(conn, issue.id(), tier, now) == 0) {
                    continue;
                }
                for (User recipient : recipients) {
                    notifications.record(conn, recipient.id(), AppNotification.CAT_SYSTEM,
                            issue.hoursOpen(now) + "h · " + issue.ownerName(), issue.summary(), VIEW);
                }
                count++;
            }
            return count;
        });
        if (escalated > 0) {
            notifications.publishCommitted();
            LOG.info("Escalated {} handover issue(s) open for more than {} hours", escalated,
                    HandoverIssue.ESCALATION_AFTER.toHours());
        }
        return escalated;
    }

    // ---------------------------------------------------------------- reading

    /**
     * The last shift that was handed over.
     *
     * <p>This is deliberately what the screen opens on. Daily management practice is that the board has to be
     * current before the next shift's meeting, which makes the handover a closing task — so the first thing
     * an incoming supervisor should see is the shift they are taking over from, not the one they are in.
     */
    public Optional<ShiftHandover> latest() {
        requireReader();
        return handovers.findLatest();
    }

    public Optional<ShiftHandover> find(LocalDate workDay, ShiftCode shift) {
        requireReader();
        return handovers.find(workDay, shift);
    }

    public Optional<ShiftHandover> findById(long handoverId) {
        requireReader();
        return handovers.findById(handoverId);
    }

    public List<ShiftHandover> recent(int limit) {
        requireReader();
        return handovers.findRecent(Math.max(1, Math.min(limit, 200)));
    }

    /** Everything still open across every shift, oldest first, escalated ones included. */
    public List<HandoverIssue> openIssues() {
        requireReader();
        return handovers.findOpenIssues();
    }

    // ---------------------------------------------------------------- guards

    private static String required(String value, String what, int limit) {
        String text = value == null ? "" : value.strip();
        if (text.isEmpty()) {
            throw UserFacingException.invalidInput("error.handover.text_required",
                    "Write down " + what + " — one word is enough, a blank is not.");
        }
        if (text.length() > limit) {
            throw UserFacingException.invalidInput("error.handover.text_too_long",
                    "Keep it to " + limit + " characters; this is read in ten minutes at a shift change.", limit);
        }
        return text;
    }

    /** Writing and picking up a handover is the job of whoever runs a shift, and the floor above them. */
    private User requireSupervisor() {
        User actor = session.requireCurrentUser();
        if (!actor.roleCode().runsProduction()) {
            throw UserFacingException.invalidState("error.access_denied",
                    "Only the shift and production leaders may hand a shift over.");
        }
        return actor;
    }

    private User requireReader() {
        return requireSupervisor();
    }
}
