package ru.mevir.nyashac;

/**
 * Тип сборки проекта.
 *
 * <p>DEV = true — отладочная сборка (DeapAC-Dev.jar): инференс идёт только по локальным
 * весам из папки плагина (plugins/DeapAC), сервер для моделей не используется.</p>
 *
 * <p>DEV = false — релизные сборки (DeapAC-Release*.jar для Java 8/17/21/26): решения
 * принимает только сервер, локальные веса в инференсе не участвуют.</p>
 */
public final class BuildType {

    /** true только в Dev-дереве; в Release-дереве стоит false. */
    public static final boolean DEV = false;

    private BuildType() {
    }
}
