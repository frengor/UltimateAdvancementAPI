private void loadPlayerMainFunction(final @NotNull UUID uuid, final @NotNull String name) throws SQLException {
    Entry<TeamProgression, Boolean> entry = loadOrRegisterPlayer(uuid, name);
    final TeamProgression loaded = entry.getKey();
    registerForJoinEvent(uuid, player -> {
        // This runs later, so the team may have been unloaded or changed
        final TeamProgression current;
        synchronized (DatabaseManager.this) {
            current = progressionCache.get(uuid);
        }
        if (current == null || !current.isValid()) {
            return; // The player is no longer loaded
        }

        callEventCatchingExceptions(new PlayerLoadingCompletedEvent(player, current));
        // Skip the JOIN events if the player has changed team in the meantime
        if (entry.getValue() && current == loaded) {
            callEventCatchingExceptions(new AsyncTeamUpdateEvent(current, uuid, Action.JOIN));
            callEventCatchingExceptions(new TeamUpdateEvent(current, uuid, TeamUpdateEvent.Action.JOIN));
        }
        main.updatePlayer(player);
        CompletableFuture.runAsync(() -> processUnredeemed(player, current));
    });
}
