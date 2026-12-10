package hu.due.rewear.service;

import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.dao.ChatDao;
import hu.due.rewear.dao.UserDao;
import hu.due.rewear.i18n.UserFacingException;
import hu.due.rewear.model.ChatMessage;
import hu.due.rewear.model.ChatRoom;
import hu.due.rewear.model.RoleCode;
import hu.due.rewear.model.User;
import hu.due.rewear.util.BusinessClock;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * Element/Matrix-style internal company messaging service supporting group rooms and 1-on-1 direct messages.
 * Room creation is restricted to {@link RoleCode#SUPER_ADMIN}, {@link RoleCode#ADMIN}, and {@link RoleCode#MANAGER};
 * {@link RoleCode#SUPER_ADMIN} and {@link RoleCode#ADMIN} are automatically members of every group room.
 */
public final class ChatService {

    private final DatabaseManager db;
    private final ChatDao chatDao;
    private final UserDao userDao;

    public ChatService(DatabaseManager db, ChatDao chatDao, UserDao userDao) {
        this.db = db;
        this.chatDao = chatDao;
        this.userDao = userDao;
    }

    public List<ChatRoom> listRoomsForUser(long userId) {
        userDao.findById(userId).ifPresent(u -> {
            if (u.roleCode() == RoleCode.SUPER_ADMIN || u.roleCode() == RoleCode.ADMIN) {
                chatDao.ensureAdminEnrolledInAllGroupRooms(u.id());
            }
        });
        return chatDao.findRoomsForUser(userId);
    }

    public List<ChatMessage> listMessages(long roomId) {
        return chatDao.findMessages(roomId);
    }

    public List<Long> listMemberIds(long roomId) {
        return chatDao.findMemberIds(roomId);
    }

    public int countTotalUnread(long userId) {
        return chatDao.countTotalUnreadForUser(userId);
    }

    /**
     * Creates a new group room and adds the creator, all {@link RoleCode#SUPER_ADMIN}/{@link RoleCode#ADMIN}
     * users automatically, plus all chosen member user IDs atomically.
     */
    public long createRoom(String name, String topic, long creatorId, Collection<Long> memberIds) {
        User creator = userDao.findById(creatorId)
                .orElseThrow(() -> new IllegalArgumentException("Creator user not found."));
        if (creator.roleCode() != RoleCode.SUPER_ADMIN
                && creator.roleCode() != RoleCode.ADMIN
                && creator.roleCode() != RoleCode.MANAGER) {
            throw UserFacingException.invalidInput("error.access_denied",
                    "Only Super Admin, Admin, and Manager can create chat rooms.");
        }
        if (name == null || name.isBlank()) {
            throw UserFacingException.invalidInput("error.chat.room_name_required", "Room name is required.");
        }
        String cleanName = name.trim();
        if (!cleanName.startsWith("#")) {
            cleanName = "#" + cleanName;
        }
        List<Long> autoAdminIds = userDao.findAll().stream()
                .filter(u -> u.roleCode() == RoleCode.SUPER_ADMIN || u.roleCode() == RoleCode.ADMIN)
                .map(User::id)
                .toList();

        final String finalName = cleanName;
        return db.executeInTransaction(conn -> {
            long roomId = chatDao.createRoom(conn, finalName, ChatRoom.TYPE_ROOM,
                    topic != null ? topic.trim() : "", creatorId, BusinessClock.now());
            chatDao.addMember(conn, roomId, creatorId);
            for (Long adminId : autoAdminIds) {
                chatDao.addMember(conn, roomId, adminId);
            }
            if (memberIds != null) {
                for (Long uid : memberIds) {
                    if (uid != null) {
                        chatDao.addMember(conn, roomId, uid);
                    }
                }
            }
            return roomId;
        });
    }

    /** Returns an existing 1-on-1 direct message room between {@code me} and {@code other}, or creates one. */
    public long getOrCreateDirectMessage(User me, User other) {
        if (me == null || other == null || me.id() == other.id()) {
            throw UserFacingException.invalidInput("error.chat.dm_other_teammate",
                    "Select another teammate for a direct message.");
        }
        Optional<Long> existing = chatDao.findDirectRoomBetween(me.id(), other.id());
        if (existing.isPresent()) {
            return existing.get();
        }
        String dmName = me.displayName() + " ↔ " + other.displayName();
        return db.executeInTransaction(conn -> {
            long roomId = chatDao.createRoom(conn, dmName, ChatRoom.TYPE_DIRECT,
                    "Direct Message", me.id(), BusinessClock.now());
            chatDao.addMember(conn, roomId, me.id());
            chatDao.addMember(conn, roomId, other.id());
            return roomId;
        });
    }

    public void addMemberToRoom(long roomId, long userId) {
        db.runInTransaction(conn -> chatDao.addMember(conn, roomId, userId));
    }

    public long sendMessage(long roomId, long senderId, String body) {
        if (body == null || body.isBlank()) {
            throw UserFacingException.invalidInput("error.chat.message_empty", "Message text cannot be empty.");
        }
        LocalDateTime now = BusinessClock.now();
        return db.executeInTransaction(conn -> {
            long msgId = chatDao.insertMessage(conn, roomId, senderId, body.trim(), now);
            chatDao.markRoomRead(conn, roomId, senderId, now);
            return msgId;
        });
    }

    public void markRoomRead(long roomId, long userId) {
        chatDao.markRoomRead(roomId, userId, BusinessClock.now());
    }
}
