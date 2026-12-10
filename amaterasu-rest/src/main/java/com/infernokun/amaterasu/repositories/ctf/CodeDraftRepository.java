package com.infernokun.amaterasu.repositories.ctf;

import com.infernokun.amaterasu.models.entities.ctf.CodeDraft;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.Optional;

@Repository
public interface CodeDraftRepository extends JpaRepository<CodeDraft, String> {
    Optional<CodeDraft> findByUserIdAndCtfEntityId(String userId, String ctfEntityId);

    @Modifying
    @Query("delete from CodeDraft d where d.ctfEntityId in :ids")
    void deleteByCtfEntityIdIn(@Param("ids") Collection<String> ids);

    @Modifying
    @Query("delete from CodeDraft d where d.userId = :userId")
    void deleteByUserId(@Param("userId") String userId);
}
