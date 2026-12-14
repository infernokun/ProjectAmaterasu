package com.infernokun.amaterasu.models.entities.lab.dto;

/** A machine file without its bytes. */
public record MachineFileView(String id, String name, String contentType, long size, String sha256) {
}
