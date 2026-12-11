package com.infernokun.amaterasu.services.alt;

import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionAttribute;

import java.lang.reflect.Method;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Classes that only call servers never open a transaction of their own, which would hold a connection throughout. */
class ServerCallTransactionsTest {
    private final AnnotationTransactionAttributeSource source = new AnnotationTransactionAttributeSource();

    @Test
    void serverCallsJoinACallersTransactionButNeverOpenOne() throws Exception {
        List<Method> calls = List.of(
                ProxmoxService.class.getMethod("deployProxmoxLab", LabTracker.class, RemoteServer.class),
                ProxmoxService.class.getMethod("resumeProxmoxLab", LabTracker.class, RemoteServer.class),
                AgentDockerClient.class.getMethod("start", LabTracker.class, RemoteServer.class, String.class),
                DockerService.class.getMethod("start", LabTracker.class, RemoteServer.class, String.class),
                LabActionService.class.getMethod("startLab", LabTracker.class, RemoteServer.class));
        for (Method call : calls) {
            TransactionAttribute attribute = source.getTransactionAttribute(call, call.getDeclaringClass());
            assertThat(attribute).as(call.toString()).isNotNull();
            assertThat(attribute.getPropagationBehavior()).as(call.toString())
                    .isEqualTo(TransactionAttribute.PROPAGATION_SUPPORTS);
        }
    }
}
