package ru.mevir.nyashac.data;

/**
 * Single tick snapshot of a player's aim state.
 */
public record AimSnapshot(
        long timestamp,
        float yaw,
        float pitch,
        float deltaYaw,
        float deltaPitch
) {}
