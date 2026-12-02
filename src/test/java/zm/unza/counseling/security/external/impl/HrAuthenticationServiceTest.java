package zm.unza.counseling.security.external.impl;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class HrAuthenticationServiceTest {

    @Test
    void olderDomainIsRetriedAsTheHrDomain() {
        assertEquals("jane.banda@unza.ac.zm", HrAuthenticationService.alternateHrEmail("jane.banda@unza.zm"));
        assertEquals("Jane.Banda@unza.ac.zm", HrAuthenticationService.alternateHrEmail(" Jane.Banda@UNZA.ZM "));
    }

    @Test
    void noRetryForOtherAddresses() {
        assertNull(HrAuthenticationService.alternateHrEmail("jane.banda@unza.ac.zm"));
        assertNull(HrAuthenticationService.alternateHrEmail("someone@gmail.com"));
        assertNull(HrAuthenticationService.alternateHrEmail(null));
    }
}
