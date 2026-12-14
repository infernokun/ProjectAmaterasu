package com.infernokun.amaterasu.repositories.lab;

import com.infernokun.amaterasu.models.entities.lab.LabMachineFile;
import com.infernokun.amaterasu.models.entities.lab.dto.MachineFileView;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface LabMachineFileRepository extends JpaRepository<LabMachineFile, String> {
    /** An environment's machine files without their bytes. */
    @Query("SELECT new com.infernokun.amaterasu.models.entities.lab.dto.MachineFileView(f.id, f.name, f.contentType, f.size, f.sha256)"
            + " FROM LabMachineFile f WHERE f.lab.id = :labId ORDER BY f.createdAt, f.name")
    List<MachineFileView> listByLab(@Param("labId") String labId);

    @Query("SELECT COALESCE(SUM(f.size), 0) FROM LabMachineFile f WHERE f.lab.id = :labId")
    long totalSize(@Param("labId") String labId);

    /** {@code length} bytes of a file from {@code start} (1-based), so a build never loads a whole file. */
    @Query(value = "SELECT SUBSTRING(data FROM :start FOR :length) FROM lab_machine_file WHERE id = :id", nativeQuery = true)
    byte[] chunk(@Param("id") String id, @Param("start") long start, @Param("length") int length);

    @Modifying
    @Query("DELETE FROM LabMachineFile f WHERE f.lab.id = :labId")
    void deleteByLabId(@Param("labId") String labId);

    @Modifying
    @Query("DELETE FROM LabMachineFile f WHERE f.id IN :ids")
    void deleteByIds(@Param("ids") List<String> ids);
}
