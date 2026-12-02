package zm.unza.counseling.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Start-up repair of account types (see AccountTypeService): students stored as USER become CLIENT
 * so they appear in the client list; counsellors stored as USER/CLIENT become COUNSELOR.
 * Admins are left alone. Idempotent.
 */
@Slf4j
@Component
public class CounselorTypeRepair {

    private final zm.unza.counseling.service.AccountTypeService accountTypes;

    public CounselorTypeRepair(zm.unza.counseling.service.AccountTypeService accountTypes) {
        this.accountTypes = accountTypes;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void repair() {
        try {
            int[] n = accountTypes.repairAll();
            if (n[0] + n[1] > 0) {
                log.info("Account type repair: {} student account(s) -> CLIENT, {} counsellor account(s) -> COUNSELOR", n[0], n[1]);
            }
        } catch (Exception e) {
            log.warn("Account type repair skipped: {}", e.getMessage());
        }
    }
}
