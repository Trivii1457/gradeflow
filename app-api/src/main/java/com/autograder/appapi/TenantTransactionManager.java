package com.autograder.appapi;

import com.autograder.shared.AuthenticatedUser;
import com.autograder.shared.CurrentUserProvider;
import jakarta.persistence.EntityManagerFactory;
import org.springframework.orm.jpa.EntityManagerFactoryUtils;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.transaction.TransactionDefinition;

/**
 * Runs every transaction of an organization's user as {@code gradeflow_tenant}, so row-level security
 * (V8) confines it to that organization. Both settings are transaction-local: the pooled connection comes back clean.
 */
public class TenantTransactionManager extends JpaTransactionManager {

    private final CurrentUserProvider currentUser;

    public TenantTransactionManager(EntityManagerFactory emf, CurrentUserProvider currentUser) {
        super(emf);
        this.currentUser = currentUser;
    }

    @Override
    protected void doBegin(Object transaction, TransactionDefinition definition) {
        super.doBegin(transaction, definition);
        var organizationId = currentUser.currentUser().map(AuthenticatedUser::organizationId).orElse(null);
        if (organizationId == null) {
            return;
        }
        var em = EntityManagerFactoryUtils.getTransactionalEntityManager(obtainEntityManagerFactory());
        try {
            em.createNativeQuery("select set_config('app.organization_id', ?1, true), "
                    + "set_config('role', 'gradeflow_tenant', true)")
                    .setParameter(1, organizationId.toString()).getSingleResult();
        } catch (RuntimeException ex) {
            // The caller does not clean up after a failed begin: unbind and release what super.doBegin bound.
            try {
                em.getTransaction().rollback();
            } catch (RuntimeException rollbackEx) {
                ex.addSuppressed(rollbackEx);
            } finally {
                doCleanupAfterCompletion(transaction);
            }
            throw ex;
        }
    }
}
