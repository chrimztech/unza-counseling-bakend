package zm.unza.counseling.service;

import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import java.util.concurrent.CompletableFuture;
import java.util.Collection;
import java.util.List;
import java.time.LocalDateTime;
import zm.unza.counseling.dto.response.NotificationPreferencesDto;
import zm.unza.counseling.entity.Notification;
import zm.unza.counseling.entity.NotificationPreference;
import zm.unza.counseling.repository.NotificationPreferenceRepository;
import zm.unza.counseling.repository.NotificationRepository;
import zm.unza.counseling.repository.UserRepository;
import zm.unza.counseling.entity.Role;
import zm.unza.counseling.entity.User;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class NotificationService {

    private final NotificationRepository notificationRepository;
    private final NotificationPreferenceRepository notificationPreferenceRepository;
    private final UserRepository userRepository;
    /** Optional: present when WebSocket messaging is configured. */
    private final ObjectProvider<SimpMessagingTemplate> messagingTemplate;

    /**
     * Crisis alert to everyone who must act on it: all active counsellors, admins and super admins
     * (link {@code staffUrl}), plus UNZA Security when {@code critical} (link to the Security dashboard).
     * Saved for the notification bell and pushed live to anyone signed in.
     */
    public void notifyCrisis(String title, String message, boolean critical, String staffUrl) {
        Set<Long> staff = activeIdsWithRole(Role.ERole.ROLE_COUNSELOR, Role.ERole.ROLE_ADMIN, Role.ERole.ROLE_SUPER_ADMIN);
        sendNotifications(staff, title, message, "CRISIS_ALERT", "CRITICAL", staffUrl);
        if (critical) {
            Set<Long> security = activeIdsWithRole(Role.ERole.ROLE_SECURITY);
            security.removeAll(staff);
            sendNotifications(security, title, message, "CRISIS_ALERT", "CRITICAL", "/security/dashboard");
        }
    }

    private Set<Long> activeIdsWithRole(Role.ERole... roles) {
        Set<Long> ids = new LinkedHashSet<>();
        for (Role.ERole r : roles) {
            userRepository.findByRolesName(r).stream()
                    .filter(u -> !Boolean.FALSE.equals(u.getActive()))
                    .forEach(u -> ids.add(u.getId()));
        }
        return ids;
    }

    /** Pushes saved notifications to their recipients' live channel (/user/queue/notifications). */
    private void pushLive(List<Notification> saved) {
        SimpMessagingTemplate template = messagingTemplate.getIfAvailable();
        if (template == null || saved.isEmpty()) return;
        try {
            // The WebSocket principal name is the user's email (see StompAuthChannelInterceptor).
            Map<Long, String> emails = userRepository.findAllById(
                            saved.stream().map(Notification::getRecipientId).distinct().toList())
                    .stream().filter(u -> u.getEmail() != null)
                    .collect(Collectors.toMap(User::getId, User::getEmail, (a, b) -> a));
            for (Notification n : saved) {
                String email = emails.get(n.getRecipientId());
                if (email != null) template.convertAndSendToUser(email, "/queue/notifications", n);
            }
        } catch (Exception ignored) {
            // Live push is best effort: the notification is already saved for the bell.
        }
    }

    /**
     * Send system notification
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public CompletableFuture<Notification> sendSystemNotification(Long userId, String title, 
                                                                String message, String priority) {
        return sendNotification(userId, title, message, "SYSTEM", priority, "/dashboard");
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public CompletableFuture<Notification> sendNotification(
            Long userId,
            String title,
            String message,
            String type,
            String priority,
            String actionUrl
    ) {
        if (userId == null) {
            return CompletableFuture.completedFuture(null);
        }

        Notification notification = new Notification();
        notification.setRecipientId(userId);
        notification.setTitle(title);
        notification.setMessage(message);
        notification.setType(type != null ? type : "SYSTEM");
        notification.setPriority(priority);
        notification.setActionUrl(actionUrl);
        notification.setIsRead(false);
        notification.setCreatedAt(LocalDateTime.now());

        return CompletableFuture.completedFuture(notificationRepository.saveAndFlush(notification));
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void sendNotifications(
            Collection<Long> userIds,
            String title,
            String message,
            String type,
            String priority,
            String actionUrl
    ) {
        if (userIds == null || userIds.isEmpty()) {
            return;
        }

        LocalDateTime now = LocalDateTime.now();
        List<Notification> notifications = userIds.stream()
                .filter(userId -> userId != null)
                .distinct()
                .map(userId -> {
                    Notification notification = new Notification();
                    notification.setRecipientId(userId);
                    notification.setTitle(title);
                    notification.setMessage(message);
                    notification.setType(type != null ? type : "SYSTEM");
                    notification.setPriority(priority);
                    notification.setActionUrl(actionUrl);
                    notification.setIsRead(false);
                    notification.setCreatedAt(now);
                    return notification;
                })
                .toList();

        if (!notifications.isEmpty()) {
            pushLive(notificationRepository.saveAllAndFlush(notifications));
        }
    }

    public List<Notification> getUserNotifications(Long userId) {
        return notificationRepository.findByRecipientIdOrderByCreatedAtDesc(userId);
    }

    public void markAsRead(Long id, Long userId) {
        Notification notification = getOwnedNotification(id, userId);

        if (!Boolean.TRUE.equals(notification.getIsRead())) {
            notification.setIsRead(true);
            notification.setReadAt(LocalDateTime.now());
            notificationRepository.save(notification);
        }
    }

    public int markAllAsRead(Long userId) {
        List<Notification> unreadNotifications =
                notificationRepository.findByRecipientIdAndIsReadOrderByCreatedAtDesc(userId, false);

        if (unreadNotifications.isEmpty()) {
            return 0;
        }

        LocalDateTime now = LocalDateTime.now();
        unreadNotifications.forEach(notification -> {
            notification.setIsRead(true);
            notification.setReadAt(now);
        });
        notificationRepository.saveAll(unreadNotifications);
        return unreadNotifications.size();
    }

    public long getUnreadCount(Long userId) {
        return notificationRepository.countByRecipientIdAndIsRead(userId, false);
    }

    public void deleteNotification(Long id, Long userId) {
        Notification notification = getOwnedNotification(id, userId);
        notificationRepository.delete(notification);
    }

    @Transactional(readOnly = true)
    public NotificationPreferencesDto getPreferences(Long userId) {
        NotificationPreference preference = notificationPreferenceRepository.findByUserId(userId)
                .orElseGet(() -> defaultPreference(userId));
        return toDto(preference);
    }

    @Transactional
    public NotificationPreferencesDto updatePreferences(Long userId, NotificationPreferencesDto dto) {
        NotificationPreference preference = notificationPreferenceRepository.findByUserId(userId)
                .orElseGet(() -> defaultPreference(userId));

        if (dto.getEmailNotifications() != null) preference.setEmailNotifications(dto.getEmailNotifications());
        if (dto.getSmsNotifications() != null) preference.setSmsNotifications(dto.getSmsNotifications());
        if (dto.getPushNotifications() != null) preference.setPushNotifications(dto.getPushNotifications());
        if (dto.getAppointmentReminders() != null) preference.setAppointmentReminders(dto.getAppointmentReminders());
        if (dto.getSessionUpdates() != null) preference.setSessionUpdates(dto.getSessionUpdates());
        if (dto.getRiskAlerts() != null) preference.setRiskAlerts(dto.getRiskAlerts());
        if (dto.getMessageNotifications() != null) preference.setMessageNotifications(dto.getMessageNotifications());
        if (dto.getSystemUpdates() != null) preference.setSystemUpdates(dto.getSystemUpdates());
        if (dto.getReminderHoursBefore() != null) preference.setReminderHoursBefore(dto.getReminderHoursBefore());

        return toDto(notificationPreferenceRepository.save(preference));
    }

    private NotificationPreference defaultPreference(Long userId) {
        NotificationPreference preference = new NotificationPreference();
        preference.setUserId(userId);
        return preference;
    }

    private NotificationPreferencesDto toDto(NotificationPreference preference) {
        return new NotificationPreferencesDto(
                String.valueOf(preference.getUserId()),
                preference.getEmailNotifications(),
                preference.getSmsNotifications(),
                preference.getPushNotifications(),
                preference.getAppointmentReminders(),
                preference.getSessionUpdates(),
                preference.getRiskAlerts(),
                preference.getMessageNotifications(),
                preference.getSystemUpdates(),
                preference.getReminderHoursBefore()
        );
    }

    private Notification getOwnedNotification(Long id, Long userId) {
        Notification notification = notificationRepository.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Notification not found"));

        if (!notification.getRecipientId().equals(userId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "You do not have access to this notification");
        }

        return notification;
    }
}
