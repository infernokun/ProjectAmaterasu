package com.infernokun.amaterasu.services.alt;

import com.infernokun.amaterasu.exceptions.RemoteCommandException;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionAttribute;

import java.lang.reflect.Method;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** SSH commands never open a transaction, so a long command holds no database connection. */
class RemoteCommandServiceTransactionsTest {
    private final AnnotationTransactionAttributeSource source = new AnnotationTransactionAttributeSource();

    private TransactionAttribute attribute(Method method) {
        return source.getTransactionAttribute(method, RemoteCommandService.class);
    }

    @Test
    void commandsJoinACallersTransactionButNeverOpenOne() throws Exception {
        Method command = RemoteCommandService.class.getMethod("handleRemoteCommand", String.class, RemoteServer.class);
        List<Method> others = List.of(
                RemoteCommandService.class.getMethod("handleRemoteCommand", String.class, RemoteServer.class, byte[].class,
                        Duration.class),
                RemoteCommandService.class.getMethod("writeRemoteFile", String.class, byte[].class, RemoteServer.class),
                RemoteCommandService.class.getMethod("validateConnection", RemoteServer.class));
        assertThat(attribute(command).getPropagationBehavior()).isEqualTo(TransactionAttribute.PROPAGATION_SUPPORTS);
        // A failed command still does not roll back the caller's work
        assertThat(attribute(command).rollbackOn(new RemoteCommandException("failed"))).isFalse();
        for (Method other : others) {
            assertThat(attribute(other).getPropagationBehavior()).as(other.toString())
                    .isEqualTo(TransactionAttribute.PROPAGATION_SUPPORTS);
        }
    }
}
