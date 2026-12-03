package com.kellen.security.identity;

import org.junit.jupiter.api.Test;
import org.springframework.boot.diagnostics.FailureAnalysis;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 启动失败分析：每种原因都给出“原因与做法”；证书缺失或过期又取不到新证书时，按签发方的失败原因给出做法。
 */
class FleetServiceIdentityFailureAnalyzerTest {

    private final FleetServiceIdentityFailureAnalyzer analyzer = new FleetServiceIdentityFailureAnalyzer();

    @Test
    void everyReasonHasAnAction() {
        for (InvalidWorkloadIdentityException.Reason reason : InvalidWorkloadIdentityException.Reason.values()) {
            FailureAnalysis analysis = analyzer.analyze(new IllegalStateException("启动失败",
                    new InvalidWorkloadIdentityException(reason, "测试：" + reason)));
            assertThat(analysis).as(reason.name()).isNotNull();
            assertThat(analysis.getDescription()).contains("测试：" + reason);
            assertThat(analysis.getAction()).as(reason.name()).isNotBlank();
        }
    }

    @Test
    void missingWithoutAppRoleTellsHowToRegister() {
        FailureAnalysis analysis = analyzer.analyze(new InvalidWorkloadIdentityException(
                InvalidWorkloadIdentityException.Reason.MISSING, "没有证书",
                new CertificateAuthorityException(CertificateAuthorityException.Reason.NO_BOOTSTRAP_CREDENTIAL, "没有 AppRole 凭据")));

        assertThat(analysis.getAction()).contains("approle.json").contains("登记");
    }

    @Test
    void expiredWithUnreachableAuthorityPointsAtOpenBao() {
        FailureAnalysis analysis = analyzer.analyze(new InvalidWorkloadIdentityException(
                InvalidWorkloadIdentityException.Reason.EXPIRED, "证书已过期",
                new CertificateAuthorityException(CertificateAuthorityException.Reason.UNREACHABLE, "连不上")));

        assertThat(analysis.getAction()).contains("OpenBao").contains("可达");
    }

    /** 启动时私钥与证书不是一对会先用 AppRole 重新取证；还失败才走到这里，做法看取证失败的原因，不再让人删文件重启。 */
    @Test
    void keyMismatchThatAppRoleCouldNotRepairPointsAtTheAppRoleFailure() {
        FailureAnalysis analysis = analyzer.analyze(new InvalidWorkloadIdentityException(
                InvalidWorkloadIdentityException.Reason.KEY_MISMATCH, "私钥与证书不是一对",
                new CertificateAuthorityException(CertificateAuthorityException.Reason.NO_BOOTSTRAP_CREDENTIAL, "没有凭据")));

        assertThat(analysis.getAction()).contains("approle.json").doesNotContain("删掉");
    }
}
