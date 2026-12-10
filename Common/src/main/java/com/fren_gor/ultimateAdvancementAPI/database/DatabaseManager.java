package com.fren_gor.ultimateAdvancementAPI.database;

import com.fren_gor.eventManagerAPI.EventManager;
import com.fren_gor.ultimateAdvancementAPI.AdvancementMain;
import com.fren_gor.ultimateAdvancementAPI.UltimateAdvancementAPI;
import com.fren_gor.ultimateAdvancementAPI.advancement.Advancement;
import com.fren_gor.ultimateAdvancementAPI.database.CacheFreeingOption.Option;
import com.fren_gor.ultimateAdvancementAPI.database.impl.InMemory;
import com.fren_gor.ultimateAdvancementAPI.database.impl.MySQL;
import com.fren_gor.ultimateAdvancementAPI.database.impl.SQLite;
import com.fren_gor.ultimateAdvancementAPI.events.PlayerLoadingCompletedEvent;
import com.fren_gor.ultimateAdvancementAPI.events.PlayerLoadingFailedEvent;
import com.fren_gor.ultimateAdvancementAPI.events.advancement.ProgressionUpdateEvent;
import com.fren_gor.ultimateAdvancementAPI.events.team.AsyncPlayerUnregisteredEvent;
import com.fren_gor.ultimateAdvancementAPI.events.team.AsyncTeamLoadEvent;
import com.fren_gor.ultimateAdvancementAPI.events.team.AsyncTeamUnloadEvent;
import com.fren_gor.ultimateAdvancementAPI.events.team.AsyncTeamUpdateEvent;
import com.fren_gor.ultimateAdvancementAPI.events.team.AsyncTeamUpdateEvent.Action;
import com.fren_gor.ultimateAdvancementAPI.events.team.TeamLoadEvent;
import com.fren_gor.ultimateAdvancementAPI.events.team.TeamUnloadEvent;
import com.fren_gor.ultimateAdvancementAPI.events.team.TeamUpdateEvent;
import com.fren_gor.ultimateAdvancementAPI.exceptions.UserNotLoadedException;
import com.fren_gor.ultimateAdvancementAPI.nms.util.ReflectionUtil;
import com.fren_gor.ultimateAdvancementAPI.util.AdvancementKey;
import com.fren_gor.ultimateAdvancementAPI.util.AdvancementUtils;
import com.google.common.base.Preconditions;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventPriority;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerLoginEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.ApiStatus.Internal;
import org.jetbrains.annotations.Contract;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Range;

import java.io.File;
import java.lang.reflect.Method;
import java.sql.SQLException;
import java.util.AbstractMap.SimpleEntry;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.logging.Level;

import static com.fren_gor.ultimateAdvancementAPI.util.AdvancementUtils.runSync;
import static com.fren_gor.ultimateAdvancementAPI.util.AdvancementUtils.uuidFromPlayer;
import static com.fren_gor.ultimateAdvancementAPI.util.AdvancementUtils.validateTeamProgression;

/**
 * The database manager. It handles the connection to the database and caches the requested values to improve performances.
 * <p>The caching system caches teams using {@link TeamProgression}s and keeps a link between each online player and the
 * associated {@link TeamProgression}. Two players who are part of the same team will always be associated to the same {@link TeamProgression} object.
 * More formally, the object returned by {@link #getTeamProgression(Player)} is the same if and only the players are members of the same team:
 * <blockquote><pre>
 * TeamProgression teamP1 = getProgression(playerOne);
 * TeamProgression teamP2 = getProgression(playerTwo);
 * if (teamP1.contains(p2)) { // Players are members of the same team
 *    assert teamP1 == teamP2;
 * } else { // Players are in two separate teams
 *    assert teamP1 != teamP2;
 * }</pre></blockquote>
 * By default, players are kept in cache until they quit.
 * However, this behavior can be overridden through the {@link #loadOfflinePlayer(UUID, CacheFreeingOption)} method,
 * which forces a player to stay in cache even if they quit. If the player is not online, they'll be loaded.
 * <p>There is, however, a limit on the maximum amount of requests a plugin can do.
 * For more information, see {@link DatabaseManager#getLoadingRequestsAmount(Plugin, UUID, CacheFreeingOption.Option)}.
 * <p>This class is thread safe.
 */
public final class DatabaseManager {

    /**
     * Max possible loading requests a plugin can make simultaneously per offline player.
     * <p>Limit is applied to automatic and manual requests separately and doesn't apply to requests which don't cache.
     */
    public static final int MAX_SIMULTANEOUS_LOADING_REQUESTS = Character.MAX_VALUE;
    private static final int LOAD_EVENTS_DELAY = 3;
    private static final boolean IS_PAPER = ReflectionUtil.classExists("io.papermc.paper.advancement.AdvancementDisplay");

    private final AdvancementMain main;
    private final Map<UUID, TeamProgression> progressionCache = new HashMap<>();
    private final Map<UUID, TempUserMetadata> tempLoaded = new HashMap<>();
    private final EventManager eventManager;
    private final IDatabase database;

    private final Map<UUID, Consumer<Player>> waitingForJoinEvent = Collections.synchronizedMap(new HashMap<>());
    private static final Consumer<Player> LOGIN_SENTINEL = p -> {
    }, JOIN_SENTINEL = p -> {
    };

    private void registerForJoinEvent(@NotNull UUID uuid, @NotNull Consumer<Player> action) {
        Preconditions.checkNotNull(uuid, "UUID is null.");
        Preconditions.checkNotNull(action, "Consumer is null");

        synchronized (waitingForJoinEvent) {
            Consumer<Player> run = waitingForJoinEvent.remove(uuid);
            // If PlayerQuitEvent has been fired the map doesn't contain the uuid
            if (run == null) {
                return;
            }
            if (run == LOGIN_SENTINEL) {
                // PlayerJoinEvent hasn't been fired yet, register the action to be scheduled by the PlayerJoinEvent
                waitingForJoinEvent.put(uuid, action);
                return;
            }
            // PlayerJoinEvent has already been fired, remove the uuid and schedule the action
            // (here run == JOIN_SENTINEL)
        }
        runSync(main, LOAD_EVENTS_DELAY, () -> {
            Player p = Bukkit.getPlayer(uuid);
            Preconditions.checkNotNull(p, "Player is null");
            action.accept(p);
        });
    }

    // Must be called async
    private void loadPlayerOnConnect(@NotNull UUID uuid, @NotNull String name) {
        try {
            Preconditions.checkNotNull(uuid, "UUID is null.");
            Preconditions.checkNotNull(name, "Name is null.");
        } catch (NullPointerException e) {
            main.getLogger().log(Level.SEVERE, "Couldn't retrieve player information, they will not be loaded from the database", e);
            return;
        }

        waitingForJoinEvent.put(uuid, LOGIN_SENTINEL);
        try {
            loadPlayerMainFunction(uuid, name);
        } catch (Exception ex) {
            main.getLogger().log(Level.SEVERE, "Cannot load player " + name, ex);
            registerForJoinEvent(uuid, p -> callEventCatchingExceptions(new PlayerLoadingFailedEvent(p, ex)));
        }
    }

    private void unloadPlayerOnQuit(@NotNull UUID uuid) {
        Preconditions.checkNotNull(uuid, "UUID is null");

        waitingForJoinEvent.remove(uuid);
        synchronized (DatabaseManager.this) {
            TempUserMetadata meta = tempLoaded.get(uuid);
            if (meta != null) {
                meta.isOnline = false;
                // If meta isn't null then a plugin is using the player's TeamProgression
            } else {
                TeamProgression t = progressionCache.remove(uuid);
                if (t != null && t.noMemberMatch(progressionCache::containsKey)) {
                    t.inCache.set(false); // Invalidate TeamProgression
                    callEventCatchingExceptions(new AsyncTeamUnloadEvent(t));
                    if (Bukkit.isPrimaryThread()) {
                        callEventCatchingExceptions(new TeamUnloadEvent(t));
                    } else {
                        runSync(main.getOwningPlugin(), () -> callEventCatchingExceptions(new TeamUnloadEvent(t)));
                    }
                }
            }
        }
    }

    /**
     * Creates a new {@code DatabaseManager} which uses an in-memory database.
     *
     * @param main The {@link AdvancementMain}.
     * @throws Exception If anything goes wrong.
     * @deprecated Use {@link AdvancementMain#enable(Callable)} instead.
     */
    @Deprecated(forRemoval = true, since = "2.5.0")
    public DatabaseManager(@NotNull AdvancementMain main) throws Exception {
        this(main, new InMemory(main));
    }

    /**
     * Creates a new {@code DatabaseManager} which uses a SQLite database.
     *
     * @param main The {@link AdvancementMain}.
     * @param dbFile The SQLite database file.
     * @throws Exception If anything goes wrong.
     * @deprecated Use {@link AdvancementMain#enable(Callable)} instead.
     */
    @Deprecated(forRemoval = true, since = "2.5.0")
    public DatabaseManager(@NotNull AdvancementMain main, @NotNull File dbFile) throws Exception {
        this(main, new SQLite(main, dbFile));
    }

    /**
     * Creates a new {@code DatabaseManager} which uses a MySQL database.
     *
     * @param main The {@link AdvancementMain}.
     * @param username The username.
     * @param password The password.
     * @param databaseName The name of the database.
     * @param host The MySQL host.
     * @param port The MySQL port. Must be greater than zero.
     * @param poolSize The pool size. Must be greater than zero.
     * @param connectionTimeout The connection timeout. Must be greater or equal to 250.
     * @throws Exception If anything goes wrong.
     * @deprecated Use {@link AdvancementMain#enable(Callable)} instead.
     */
    @Deprecated(forRemoval = true, since = "2.5.0")
    public DatabaseManager(@NotNull AdvancementMain main, @NotNull String username, @NotNull String password, @NotNull String databaseName, @NotNull String host, @Range(from = 1, to = Integer.MAX_VALUE) int port, @Range(from = 1, to = Integer.MAX_VALUE) int poolSize, @Range(from = 250, to = Long.MAX_VALUE) long connectionTimeout) throws Exception {
        this(main, new MySQL(main, username, password, databaseName, host, port, poolSize, connectionTimeout));
    }

    /**
     * Internal use only, use {@link AdvancementMain#enable(Callable)} instead.
     * <p>Creates a new {@code DatabaseManager} with the provided database instance.
     *
     * @param main The {@link AdvancementMain}.
     * @param database The Database instance
     * @throws Exception If anything goes wrong.
     */
    @Internal
    public DatabaseManager(@NotNull AdvancementMain main, @NotNull IDatabase database) throws Exception {
        Preconditions.checkNotNull(main, "AdvancementMain is null.");
        Preconditions.checkNotNull(database, "Database is null.");
        this.main = main;
        this.eventManager = main.getEventManager();
        this.database = database;
        commonSetUp();
    }

    private void commonSetUp() throws SQLException {
        // Run it sync to avoid using uninitialized database
        database.setUp();

        // Don't use PlayerLoginEvent on Paper 1.21.7+
        if (IS_PAPER && (ReflectionUtil.MAJOR_VERSION >= 26 || (ReflectionUtil.MAJOR_VERSION == 1 && (ReflectionUtil.VERSION > 21 || (ReflectionUtil.VERSION == 21 && ReflectionUtil.MINOR_VERSION >= 7))))) {
            // Must use reflections since we're compiling using the Spigot artifact
            Class<? extends Event> playerConnectionInitialConfigureEventClass, playerConnectionCloseEventClass;
            Method getConnection, getProfile, getId, getName, getPlayerUniqueId;
            try {
                playerConnectionInitialConfigureEventClass = (Class<? extends Event>) Class.forName("io.papermc.paper.event.connection.configuration.PlayerConnectionInitialConfigureEvent");
                playerConnectionCloseEventClass = (Class<? extends Event>) Class.forName("com.destroystokyo.paper.event.player.PlayerConnectionCloseEvent");
                Class<?> playerConfigurationConnectionClass = Class.forName("io.papermc.paper.connection.PlayerConfigurationConnection");
                Class<?> playerProfileClass = Class.forName("com.destroystokyo.paper.profile.PlayerProfile");
                getConnection = playerConnectionInitialConfigureEventClass.getDeclaredMethod("getConnection");
                getProfile = playerConfigurationConnectionClass.getDeclaredMethod("getProfile");
                getId = playerProfileClass.getDeclaredMethod("getId");
                getName = playerProfileClass.getDeclaredMethod("getName");
                getPlayerUniqueId = playerConnectionCloseEventClass.getDeclaredMethod("getPlayerUniqueId");
            } catch (ReflectiveOperationException e) {
                throw new RuntimeException(e);
            }
            eventManager.register(this, playerConnectionInitialConfigureEventClass, EventPriority.LOWEST, e -> {
                // This is effectively calling:
                //
                // PlayerProfile profile = e.getConnection().getProfile();
                // UUID uuid = profile.getId();
                // String name = profile.getName();

                try {
                    Object connection = getConnection.invoke(e);
                    Object profile = getProfile.invoke(connection);
                    UUID uuid = (UUID) getId.invoke(profile);
                    String name = (String) getName.invoke(profile);
                    CompletableFuture.runAsync(() -> {
                        loadPlayerOnConnect(uuid, name);
                    });
                } catch (ReflectiveOperationException ex) {
                    throw new RuntimeException(ex);
                }
            });
            eventManager.register(this, playerConnectionCloseEventClass, e -> {
                try {
                    UUID uuid = (UUID) getPlayerUniqueId.invoke(e);
                    unloadPlayerOnQuit(uuid);
                } catch (ReflectiveOperationException ex) {
                    throw new RuntimeException(ex);
                }
            });
        } else {
            eventManager.register(this, PlayerLoginEvent.class, EventPriority.LOWEST, e -> {
                UUID uuid = e.getPlayer().getUniqueId();
                String name = e.getPlayer().getName();
                CompletableFuture.runAsync(() -> {
                    loadPlayerOnConnect(uuid, name);
                });
            });
        }

        eventManager.register(this, PlayerJoinEvent.class, EventPriority.MONITOR, e -> {
            Consumer<Player> action;
            synchronized (waitingForJoinEvent) {
                action = waitingForJoinEvent.remove(e.getPlayer().getUniqueId());
                if (action == null) {
                    return;
                }
                if (action == LOGIN_SENTINEL || action == JOIN_SENTINEL) { // The second case shouldn't happen, just to be sure
                    // registerForJoinEvent hasn't been called yet, add uuid->JOIN_SENTINEL to the map (see registerForJoinEvent(...))
                    waitingForJoinEvent.put(e.getPlayer().getUniqueId(), JOIN_SENTINEL);
                    return;
                }
            }
            runSync(main, LOAD_EVENTS_DELAY, () -> {
                action.accept(e.getPlayer());
            });
        });
        eventManager.register(this, PlayerQuitEvent.class, EventPriority.MONITOR, e -> {
            unloadPlayerOnQuit(e.getPlayer().getUniqueId());
        });
        eventManager.register(this, PluginDisableEvent.class, EventPriority.HIGHEST, e -> {
            synchronized (DatabaseManager.this) {
                List<UUID> list = new LinkedList<>();
                for (Entry<UUID, TempUserMetadata> en : tempLoaded.entrySet()) {
                    // Make sure they will be unloaded
                    if (en.getValue().pluginRequests.remove(e.getPlugin()) != null) {
                        list.add(en.getKey());
                    }
                }
                for (UUID u : list) {
                    // Handle unload
                    unloadOfflinePlayer(u, e.getPlugin());
                }
            }
        });
        CompletableFuture.runAsync(() -> {
            try {
                database.clearUpTeams();
            } catch (SQLException e) {
                System.err.println("Cannot clear up unused team ids:");
                e.printStackTrace();
            }
        });
    }

    /**
     * Closes the connection to the database and frees the cache.
     * <p>This method does not call {@link Event}s.
     */
    public void unregister() {
        if (eventManager.isEnabled())
            eventManager.unregister(this);
        try {
            database.close();
        } catch (SQLException e) {
            e.printStackTrace();
        }
        synchronized (this) {
            tempLoaded.clear();
            progressionCache.forEach((u, t) -> t.inCache.set(false)); // Invalidate TeamProgression
            progressionCache.clear();
        }
    }

    /**
     * Main function to load the provided player from the database.
     * <p><strong>Should be called async.</strong>
     *
     * @param uuid The {@link UUID} of player to load.
     * @param name The name of player to load.
     * @throws SQLException If anything goes wrong.
     */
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

    /**
     * Load the provided player from the database. If they are not present, this method registers they.
     * <p><strong>Should be called async.</strong>
     *
     * @param uuid The {@link UUID} of player to load.
     * @param name The name of player to load.
     * @return A pair containing the loaded {@link TeamProgression} and a {@code boolean},
     *     which is {@code true} if and only if the player was not found in the database.
     * @throws SQLException If anything goes wrong.
     */
    @NotNull
    private synchronized Entry<TeamProgression, Boolean> loadOrRegisterPlayer(final @NotNull UUID uuid, final @NotNull String name) throws SQLException {
        TeamProgression pro = progressionCache.get(uuid);
        if (pro != null) {
            // Don't let player to be unloaded from cache
            TempUserMetadata meta = tempLoaded.get(uuid);
            if (meta != null) {
                meta.isOnline = true;
            }
            return new SimpleEntry<>(pro, false);
        }

        pro = searchTeamProgressionDeeply(uuid);
        if (pro != null) {
            progressionCache.put(uuid, pro); // Direct caching
            updatePlayerName(uuid, name);
            return new SimpleEntry<>(pro, false);
        }

        Entry<TeamProgression, Boolean> e = database.loadOrRegisterPlayer(uuid, name);
        updatePlayerName(uuid, name);
        e.getKey().inCache.set(true); // Set TeamProgression valid
        progressionCache.put(uuid, e.getKey());
        callEventCatchingExceptions(new AsyncTeamLoadEvent(e.getKey()));
        runSync(main, () -> callEventCatchingExceptions(new TeamLoadEvent(e.getKey())));
        return e;
    }

    /**
     * Search if the provided player's team is already in cache (so if any other team member is loaded)
     * and returns the {@link TeamProgression} object.
     *
     * @param uuid The player {@link UUID}.
     * @return The player team if found, {@code null} otherwise.
     */
    @Nullable
    private synchronized TeamProgression searchTeamProgressionDeeply(@NotNull UUID uuid) {
        for (TeamProgression progression : progressionCache.values()) {
            if (progression.contains(uuid)) {
                return progression;
            }
        }
        return null;
    }

    /**
     * Process unredeemed advancements for the provided player and team. The player is assumed to be in the team.
     * <p><strong>Should be called async.</strong>
     *
     * @param player The player.
     * @param pro The player's team.
     */
    private void processUnredeemed(final @NotNull Player player, final @NotNull TeamProgression pro) {
        final List<Entry<AdvancementKey, Boolean>> list;
        try {
            list = database.getUnredeemed(pro.getTeamId());
        } catch (SQLException e) {
            System.err.println("Cannot fetch unredeemed advancements:");
            e.printStackTrace();
            return;
        }

        if (list.size() != 0)
            runSync(main, () -> {
                Iterator<Entry<AdvancementKey, Boolean>> it = list.iterator();
                final List<Entry<Advancement, Boolean>> advs = new LinkedList<>();
                while (it.hasNext()) {
                    Entry<AdvancementKey, Boolean> k = it.next();
                    Advancement a = main.getAdvancement(k.getKey());
                    if (a == null || !a.getAdvancementTab().isShownTo(player)) {
                        it.remove();
                    } else {
                        advs.add(new SimpleEntry<>(a, k.getValue()));
                    }
                }
                if (advs.size() != 0)
                    CompletableFuture.runAsync(() -> {
                        try {
                            database.unsetUnredeemed(list, pro.getTeamId());
                        } catch (SQLException e) {
                            System.err.println("Cannot unset unredeemed advancements:");
                            e.printStackTrace();
                            return;
                        }
                        runSync(main, () -> {
                            for (Entry<Advancement, Boolean> e : advs) {
                                e.getKey().onGrant(player, e.getValue());
                            }
                        });
                    });
            });
    }

    /**
     * Updates the name of the specified player in the database.
     *
     * @param player The player to update.
     * @return A {@link CompletableFuture} which provides the {@link Result} of the operation.
     * @see UltimateAdvancementAPI#updatePlayerName(Player)
     */
    @NotNull
    public CompletableFuture<Result> updatePlayerName(@NotNull Player player) {
        Preconditions.checkNotNull(player, "Player cannot be null.");
        return updatePlayerName(player.getUniqueId(), player.getName());
    }

    @NotNull
    private CompletableFuture<Result> updatePlayerName(@NotNull UUID uuid, @NotNull String name) {
        Preconditions.checkNotNull(uuid, "UUID is null.");
        Preconditions.checkNotNull(name, "Name is null.");
        return CompletableFuture.supplyAsync(() -> {
            try {
                database.updatePlayerName(uuid, name);
            } catch (SQLException e) {
                System.err.println("Cannot update player " + name + " name:");
                e.printStackTrace();
                return new Result(e);
            } catch (Exception e) {
                return new Result(e);
            }
            return Result.SUCCESSFUL;
        });
    }

    /**
     * Moves the provided player from their team to the second player's one.
     *
     * @param playerToMove The player to move.
     * @param otherTeamMember A player of the destination team.
     * @return A {@link CompletableFuture} which provides the {@link Result} of the operation.
     * @throws UserNotLoadedException If the player was not loaded into the cache.
     * @see UltimateAdvancementAPI#updatePlayerTeam(Player, Player, Consumer)
     */
    @NotNull
    public CompletableFuture<Result> updatePlayerTeam(@NotNull Player playerToMove, @NotNull Player otherTeamMember) throws UserNotLoadedException {
        return updatePlayerTeam(playerToMove, getTeamProgression(otherTeamMember));
    }

    /**
     * Moves the provided player from their team to the second player's one.
     *
     * @param playerToMove The {@link UUID} of the player to move.
     * @param otherTeamMember The {@link UUID} of a player of the destination team.
     * @return A {@link CompletableFuture} which provides the {@link Result} of the operation.
     * @throws UserNotLoadedException If the player was not loaded into the cache.
     * @see UltimateAdvancementAPI#updatePlayerTeam(UUID, UUID, Consumer)
     */
    @NotNull
    public CompletableFuture<Result> updatePlayerTeam(@NotNull UUID playerToMove, @NotNull UUID otherTeamMember) throws UserNotLoadedException {
        return updatePlayerTeam(playerToMove, Bukkit.getPlayer(playerToMove), getTeamProgression(otherTeamMember));
    }

    /**
     * Moves the provided player from their team to the specified one.
     *
     * @param playerToMove The player to move.
     * @param otherTeamProgression The {@link TeamProgression} of the target team.
     * @return A {@link CompletableFuture} which provides the {@link Result} of the operation.
     * @throws UserNotLoadedException If the player was not loaded into the cache.
     */
    @NotNull
    public CompletableFuture<Result> updatePlayerTeam(@NotNull Player playerToMove, @NotNull TeamProgression otherTeamProgression) throws UserNotLoadedException {
        return updatePlayerTeam(uuidFromPlayer(playerToMove), playerToMove, otherTeamProgression);
    }

    @NotNull
    private CompletableFuture<Result> updatePlayerTeam(@NotNull UUID playerToMove, @Nullable Player ptm, @NotNull TeamProgression otherTeamProgression) throws UserNotLoadedException {
        Preconditions.checkNotNull(playerToMove, "Player to move is null.");
        validateTeamProgression(otherTeamProgression);

        synchronized (DatabaseManager.this) {
            if (!progressionCache.containsKey(playerToMove)) {
                throw new UserNotLoadedException(playerToMove);
            }
        }

        if (otherTeamProgression.contains(playerToMove)) {
            // Player is already in that team
            return CompletableFuture.completedFuture(Result.SUCCESSFUL);
        }

        return CompletableFuture.supplyAsync(() -> {
            try {
                database.movePlayer(playerToMove, otherTeamProgression.getTeamId());
            } catch (SQLException e) {
                System.err.println("Cannot move player " + (ptm == null ? playerToMove : ptm) + " into team " + otherTeamProgression.getTeamId());
                e.printStackTrace();
                return new Result(e);
            } catch (Exception e) {
                return new Result(e);
            }

            final TeamProgression pro;
            boolean teamUnloaded;
            synchronized (DatabaseManager.this) {
                pro = progressionCache.get(playerToMove);
                if (pro != null) {
                    callEventCatchingExceptions(new AsyncTeamUpdateEvent(pro, playerToMove, Action.LEAVE));
                }

                otherTeamProgression.addMember(playerToMove);
                progressionCache.put(playerToMove, otherTeamProgression);

                if (pro != null) {
                    pro.removeMember(playerToMove);
                    teamUnloaded = pro.noMemberMatch(progressionCache::containsKey);
                    if (teamUnloaded) {
                        pro.inCache.set(false); // Invalidate TeamProgression
                        callEventCatchingExceptions(new AsyncTeamUnloadEvent(pro));
                    }
                } else {
                    teamUnloaded = false;
                }
                callEventCatchingExceptions(new AsyncTeamUpdateEvent(otherTeamProgression, playerToMove, Action.JOIN));
            }

            runSync(main, () -> {
                if (pro != null)
                    callEventCatchingExceptions(new TeamUpdateEvent(pro, playerToMove, TeamUpdateEvent.Action.LEAVE));
                if (teamUnloaded)
                    callEventCatchingExceptions(new TeamUnloadEvent(pro));
                callEventCatchingExceptions(new TeamUpdateEvent(otherTeamProgression, playerToMove, TeamUpdateEvent.Action.JOIN));
                if (ptm != null)
                    main.updatePlayer(ptm);
            });

            if (ptm != null) {
                processUnredeemed(ptm, otherTeamProgression);
            }
            return Result.SUCCESSFUL;
        });
    }

    /**
     * Moves the provided player into a new team.
     *
     * @param player The player.
     * @return A {@link CompletableFuture}&lt;{@link ObjectResult}&gt; which provides the new player team's {@link TeamProgression}.
     * @throws UserNotLoadedException If the player was not loaded into the cache.
     * @see UltimateAdvancementAPI#movePlayerInNewTeam(Player)
     */
    public CompletableFuture<ObjectResult<@NotNull TeamProgression>> movePlayerInNewTeam(@NotNull Player player) throws UserNotLoadedException {
        return movePlayerInNewTeam(uuidFromPlayer(player), player);
    }

    /**
     * Moves the provided player into a new team.
     *
     * @param uuid The {@link UUID} of the player.
     * @return A {@link CompletableFuture}&lt;{@link ObjectResult}&gt; which provides the new player team's {@link TeamProgression}.
     * @throws UserNotLoadedException If the player was not loaded into the cache.
     * @see UltimateAdvancementAPI#movePlayerInNewTeam(UUID)
     */
    public CompletableFuture<ObjectResult<@NotNull TeamProgression>> movePlayerInNewTeam(@NotNull UUID uuid) throws UserNotLoadedException {
        return movePlayerInNewTeam(uuid, Bukkit.getPlayer(uuid));
    }

    private CompletableFuture<ObjectResult<@NotNull TeamProgression>> movePlayerInNewTeam(@NotNull UUID uuid, @Nullable Player ptr) throws UserNotLoadedException {
        Preconditions.checkNotNull(uuid, "UUID is null.");
        synchronized (DatabaseManager.this) {
            if (!progressionCache.containsKey(uuid)) {
                throw new UserNotLoadedException(uuid);
            }
        }

        return CompletableFuture.supplyAsync(() -> {
            final TeamProgression newPro;
            try {
                newPro = database.movePlayerInNewTeam(uuid);
            } catch (SQLException e) {
                System.err.println("Cannot remove player " + (ptr == null ? uuid : ptr.getName()) + " from their team:");
                e.printStackTrace();
                return new ObjectResult<>(e);
            } catch (Exception e) {
                return new ObjectResult<>(e);
            }
            final TeamProgression pro;
            final boolean teamUnloaded;
            synchronized (DatabaseManager.this) {
                pro = progressionCache.get(uuid);
                if (pro != null) {
                    callEventCatchingExceptions(new AsyncTeamUpdateEvent(pro, uuid, Action.LEAVE));
                }

                newPro.inCache.set(true); // Set TeamProgression valid
                progressionCache.put(uuid, newPro);

                if (pro != null) {
                    pro.removeMember(uuid);
                    teamUnloaded = pro.noMemberMatch(progressionCache::containsKey);
                    if (teamUnloaded) {
                        pro.inCache.set(false); // Invalidate TeamProgression
                        callEventCatchingExceptions(new AsyncTeamUnloadEvent(pro));
                    }
                } else {
                    teamUnloaded = false;
                }
                callEventCatchingExceptions(new AsyncTeamLoadEvent(newPro));
                callEventCatchingExceptions(new AsyncTeamUpdateEvent(newPro, uuid, Action.JOIN));
            }

            runSync(main, () -> {
                if (pro != null)
                    callEventCatchingExceptions(new TeamUpdateEvent(pro, uuid, TeamUpdateEvent.Action.LEAVE));
                if (teamUnloaded)
                    callEventCatchingExceptions(new TeamUnloadEvent(pro));
                callEventCatchingExceptions(new TeamLoadEvent(newPro));
                callEventCatchingExceptions(new TeamUpdateEvent(newPro, uuid, TeamUpdateEvent.Action.JOIN));
                if (ptr != null)
                    main.updatePlayer(ptr);
            });
            return new ObjectResult<>(newPro);
        });
    }

    /**
     * Unregisters the provided player. The player must be offline and not loaded into the cache.
     *
     * @param player The player to unregister.
     * @return A {@link CompletableFuture} which provides the {@link Result} of the operation.
     * @throws IllegalStateException If the player is online or loaded into the cache.
     * @see UltimateAdvancementAPI#unregisterOfflinePlayer(OfflinePlayer)
     */
    public CompletableFuture<Result> unregisterOfflinePlayer(@NotNull OfflinePlayer player) throws IllegalStateException {
        return unregisterOfflinePlayer(uuidFromPlayer(player));
    }

    /**
     * Unregisters the provided player. The player must be offline and not loaded into the cache.
     *
     * @param uuid The {@link UUID} of the player to unregister.
     * @return A {@link CompletableFuture} which provides the {@link Result} of the operation.
     * @throws IllegalStateException If the player is online or loaded into the cache.
     * @see UltimateAdvancementAPI#unregisterOfflinePlayer(UUID)
     */
    public CompletableFuture<Result> unregisterOfflinePlayer(@NotNull UUID uuid) throws IllegalStateException {
        Preconditions.checkNotNull(uuid, "UUID is null.");
        AdvancementUtils.checkSync();
        if (Bukkit.getPlayer(uuid) != null)
            throw new IllegalStateException("Player is online.");
        synchronized (DatabaseManager.this) {
            if (tempLoaded.containsKey(uuid))
                throw new IllegalStateException("Player is temporary loaded.");
        }

        return CompletableFuture.supplyAsync(() -> {
            try {
                database.unregisterPlayer(uuid);
            } catch (SQLException e) {
                System.err.println("Cannot unregister player " + uuid + ':');
                e.printStackTrace();
                return new Result(e);
            } catch (Exception e) {
                return new Result(e);
            }

            callEventCatchingExceptions(new AsyncPlayerUnregisteredEvent(uuid));
            return Result.SUCCESSFUL;
        });
    }

    /**
     * Updates the progression of the specified advancement.
     *
     * @param key The advancement key.
     * @param player The player who made the advancement.
     * @param newProgression The new progression.
     * @return The old progression.
     * @throws UserNotLoadedException If the player was not loaded into the cache.
     */
    public int updateProgression(@NotNull AdvancementKey key, @NotNull Player player, @Range(from = 0, to = Integer.MAX_VALUE) int newProgression) throws UserNotLoadedException {
        return updateProgression(key, uuidFromPlayer(player), newProgression);
    }

    /**
     * Updates the progression of the specified advancement.
     *
     * @param key The advancement key.
     * @param uuid The {@link UUID} of the player who made the advancement.
     * @param newProgression The new progression.
     * @return The old progression.
     * @throws UserNotLoadedException If the player was not loaded into the cache.
     */
    public int updateProgression(@NotNull AdvancementKey key, @NotNull UUID uuid, @Range(from = 0, to = Integer.MAX_VALUE) int newProgression) throws UserNotLoadedException {
        return updateProgression(key, getTeamProgression(uuid), newProgression);
    }

    /**
     * Updates the progression of the specified advancement.
     *
     * @param key The advancement key.
     * @param progression The {@link TeamProgression} of the team which made the advancement.
     * @param newProgression The new progression.
     * @return The old progression.
     */
    public int updateProgression(@NotNull AdvancementKey key, @NotNull TeamProgression progression, @Range(from = 0, to = Integer.MAX_VALUE) int newProgression) {
        return updateProgressionWithCompletable(key, progression, newProgression).getKey();
    }

    /**
     * Updates the progression of the specified advancement.
     *
     * @param key The advancement key.
     * @param player The player who made the advancement.
     * @param newProgression The new progression.
     * @return A pair containing the old progression and a {@link CompletableFuture} which provides the {@link Result} of the operation.
     * @throws UserNotLoadedException If the player was not loaded into the cache.
     */
    @NotNull
    public Entry<Integer, CompletableFuture<Result>> updateProgressionWithCompletable(@NotNull AdvancementKey key, @NotNull Player player, @Range(from = 0, to = Integer.MAX_VALUE) int newProgression) throws UserNotLoadedException {
        return updateProgressionWithCompletable(key, uuidFromPlayer(player), newProgression);
    }

    /**
     * Updates the progression of the specified advancement.
     *
     * @param key The advancement key.
     * @param uuid The {@link UUID} of the player who made the advancement.
     * @param newProgression The new progression.
     * @return A pair containing the old progression and a {@link CompletableFuture} which provides the {@link Result} of the operation.
     * @throws UserNotLoadedException If the player was not loaded into the cache.
     */
    @NotNull
    public Entry<Integer, CompletableFuture<Result>> updateProgressionWithCompletable(@NotNull AdvancementKey key, @NotNull UUID uuid, @Range(from = 0, to = Integer.MAX_VALUE) int newProgression) throws UserNotLoadedException {
        return updateProgressionWithCompletable(key, getTeamProgression(uuid), newProgression);
    }

    /**
     * Updates the progression of the specified advancement.
     *
     * @param key The advancement key.
     * @param progression The {@link TeamProgression} of the team which made the advancement.
     * @param newProgression The new progression.
     * @return A pair containing the old progression and a {@link CompletableFuture} which provides the {@link Result} of the operation.
     */
    @NotNull
    public Entry<Integer, CompletableFuture<Result>> updateProgressionWithCompletable(@NotNull AdvancementKey key, @NotNull TeamProgression progression, @Range(from = 0, to = Integer.MAX_VALUE) int newProgression) {
        Preconditions.checkNotNull(key, "Key is null.");
        validateTeamProgression(progression);
        Preconditions.checkArgument(progression.getSize() > 0, "TeamProgression doesn't contain any player.");
        AdvancementUtils.checkSync();

        int old = progression.updateProgression(key, newProgression);

        if (old != newProgression) { // Don't update if the progression isn't being changed
            callEventCatchingExceptions(new ProgressionUpdateEvent(progression, old, newProgression, key));

            return new SimpleEntry<>(old, CompletableFuture.supplyAsync(() -> {
                try {
                    database.updateAdvancement(key, progression.getTeamId(), newProgression);
                } catch (SQLException e) {
                    System.err.println("Cannot update advancement " + key + " to team " + progression.getTeamId() + ':');
                    e.printStackTrace();
                    return new Result(e);
                } catch (Exception e) {
                    return new Result(e);
                }
                return Result.SUCCESSFUL;
            }));
        }
        return new SimpleEntry<>(old, CompletableFuture.completedFuture(Result.SUCCESSFUL));
    }

    /**
     * Returns the {@link TeamProgression} of the team of the provided player.
     *
     * @param player The player.
     * @return The {@link TeamProgression} of the player's team.
     * @throws UserNotLoadedException If the player was not loaded into the cache.
     * @see UltimateAdvancementAPI#getTeamProgression(Player)
     */
    @NotNull
    public TeamProgression getTeamProgression(@NotNull Player player) throws UserNotLoadedException {
        return getTeamProgression(uuidFromPlayer(player));
    }

    /**
     * Returns the {@link TeamProgression} of the team of the provided player.
     *
     * @param uuid The {@link UUID} of the player.
     * @return The {@link TeamProgression} of the player's team.
     * @throws UserNotLoadedException If the player was not loaded into the cache.
     * @see UltimateAdvancementAPI#getTeamProgression(UUID)
     */
    @NotNull
    public synchronized TeamProgression getTeamProgression(@NotNull UUID uuid) throws UserNotLoadedException {
        Preconditions.checkNotNull(uuid, "UUID is null.");
        TeamProgression pro = progressionCache.get(uuid);
        AdvancementUtils.checkTeamProgressionNotNull(pro, uuid);
        return pro;
    }

    /**
     * Returns whether the provided player is loaded into the cache.
     *
     * @param player The player.
     * @return Whether the provided player is loaded into the cache.
     * @see UltimateAdvancementAPI#isLoaded(Player)
     */
    @Contract(pure = true)
    public boolean isLoaded(@NotNull Player player) {
        return isLoaded(uuidFromPlayer(player));
    }

    /**
     * Returns whether the provided offline player is loaded into the cache.
     *
     * @param player The player.
     * @return Whether the provided offline player is loaded into the cache.
     * @see UltimateAdvancementAPI#isLoaded(OfflinePlayer)
     */
    @Contract(pure = true)
    public boolean isLoaded(@NotNull OfflinePlayer player) {
        return isLoaded(uuidFromPlayer(player));
    }

    /**
     * Returns whether the provided player is loaded into the cache.
     *
     * @param uuid The {@link UUID} of the player.
     * @return Whether the provided player is loaded into the cache.
     * @see UltimateAdvancementAPI#isLoaded(UUID)
     */
    @Contract(pure = true, value = "null -> false")
    public synchronized boolean isLoaded(UUID uuid) {
        return progressionCache.containsKey(uuid);
    }

    /**
     * Returns whether the provided player is online and loaded into the cache.
     *
     * @param player The player.
     * @return Whether the provided player is online and loaded into the cache.
     */
    @Contract(pure = true)
    public boolean isLoadedAndOnline(@NotNull Player player) {
        return isLoadedAndOnline(uuidFromPlayer(player));
    }

    /**
     * Returns whether the provided player is online and loaded into the cache.
     *
     * @param uuid The {@link UUID} of the player.
     * @return Whether the provided player is online and loaded into the cache.
     */
    @Contract(pure = true, value = "null -> false")
    public synchronized boolean isLoadedAndOnline(UUID uuid) {
        if (isLoaded(uuid)) {
            TempUserMetadata t = tempLoaded.get(uuid);
            return t == null || t.isOnline;
        }
        return false;
    }

    /**
     * Returns the number of currently active loading requests done by a plugin for the specified player with the provided {@link CacheFreeingOption.Option}.
     * <p>There is a maximum per-plugin amount of requests that can be done for each player, which is {@link #MAX_SIMULTANEOUS_LOADING_REQUESTS}.
     * <p>This limit is applied to <a href="./CacheFreeingOption.Option.html#AUTOMATIC"><code>CacheFreeingOption.Option#AUTOMATIC</code></a> and <a href="./CacheFreeingOption.Option.html#MANUAL"><code>CacheFreeingOption.Option#MANUAL</code></a> separately
     * (so a plugin can do maximum {@link #MAX_SIMULTANEOUS_LOADING_REQUESTS} automatic requests and {@link #MAX_SIMULTANEOUS_LOADING_REQUESTS} manual requests simultaneously).
     * Since <a href="./CacheFreeingOption.Option.html#DONT_CACHE"><code>CacheFreeingOption.Option#DONT_CACHE</code></a> doesn't cache, no limit is applied to it.
     *
     * @param plugin The plugin.
     * @param uuid The {@link UUID} of the player.
     * @param type The {@link CacheFreeingOption.Option}.
     * @return The number of the currently active player loading requests.
     * @see UltimateAdvancementAPI#getLoadingRequestsAmount(UUID, CacheFreeingOption.Option)
     */
    @Contract(pure = true)
    @Range(from = 0, to = MAX_SIMULTANEOUS_LOADING_REQUESTS)
    public synchronized int getLoadingRequestsAmount(@NotNull Plugin plugin, @NotNull UUID uuid, @NotNull CacheFreeingOption.Option type) {
        Preconditions.checkNotNull(plugin, "Plugin is null.");
        Preconditions.checkNotNull(uuid, "UUID is null.");
        Preconditions.checkNotNull(type, "CacheFreeingOption.Option is null.");
        TempUserMetadata t = tempLoaded.get(uuid);
        if (t == null) {
            return 0;
        }
        return switch (type) {
            case AUTOMATIC -> t.getAuto(plugin);
            case MANUAL -> t.getManual(plugin);
            default -> 0;
        };
    }

    /**
     * Returns whether the provided advancement is unredeemed for the specified player.
     *
     * @param key The advancement key.
     * @param uuid The {@link UUID} of the player.
     * @return A {@link CompletableFuture}&lt;{@link ObjectResult}&gt; which provides a boolean value that is {@code true} if the
     *     provided advancement is unredeemed for the specified player, false otherwise.
     * @throws UserNotLoadedException If the player was not loaded into the cache.
     * @see UltimateAdvancementAPI#isUnredeemed(Advancement, UUID, Consumer)
     */
    @NotNull
    public CompletableFuture<ObjectResult<@NotNull Boolean>> isUnredeemed(@NotNull AdvancementKey key, @NotNull UUID uuid) throws UserNotLoadedException {
        return isUnredeemed(key, getTeamProgression(uuid));
    }

    /**
     * Returns whether the provided advancement is unredeemed for the specified team.
     *
     * @param key The advancement key.
     * @param pro The {@link TeamProgression} of the team.
     * @return A {@link CompletableFuture}&lt;{@link ObjectResult}&gt; which provides a boolean value that is {@code true} if the
     *     provided advancement is unredeemed for the specified player, false otherwise.
     */
    @NotNull
    public CompletableFuture<ObjectResult<@NotNull Boolean>> isUnredeemed(@NotNull AdvancementKey key, @NotNull TeamProgression pro) {
        Preconditions.checkNotNull(key, "AdvancementKey is null.");
        validateTeamProgression(pro);
        return CompletableFuture.supplyAsync(() -> {
            try {
                return new ObjectResult<>(database.isUnredeemed(key, pro.getTeamId()));
            } catch (SQLException e) {
                System.err.println("Cannot fetch unredeemed advancements of team " + pro.getTeamId() + ':');
                e.printStackTrace();
                return new ObjectResult<>(e);
            } catch (Exception e) {
                e.printStackTrace();
                return new ObjectResult<>(e);
            }
        });
    }

    /**
     * Sets an advancement unredeemed for the specified player.
     *
     * @param key The advancement key.
     * @param giveRewards Whether advancement rewards will be given on redeem.
     * @param uuid The {@link UUID} of the player.
     * @return A {@link CompletableFuture} which provides the {@link Result} of the operation.
     * @throws UserNotLoadedException If the player was not loaded into the cache.
     * @see UltimateAdvancementAPI#setUnredeemed(Advancement, UUID, boolean, Consumer)
     */
    @NotNull
    public CompletableFuture<Result> setUnredeemed(@NotNull AdvancementKey key, boolean giveRewards, @NotNull UUID uuid) throws UserNotLoadedException {
        return setUnredeemed(key, giveRewards, getTeamProgression(uuid));
    }

    /**
     * Sets an advancement unredeemed for the specified team.
     *
     * @param key The advancement key.
     * @param giveRewards Whether advancement rewards will be given on redeem.
     * @param pro The {@link TeamProgression} of the team.
     * @return A {@link CompletableFuture} which provides the {@link Result} of the operation.
     */
    @NotNull
    public CompletableFuture<Result> setUnredeemed(@NotNull AdvancementKey key, boolean giveRewards, @NotNull TeamProgression pro) {
        Preconditions.checkNotNull(key, "AdvancementKey is null.");
        validateTeamProgression(pro);
        return CompletableFuture.supplyAsync(() -> {
            try {
                database.setUnredeemed(key, giveRewards, pro.getTeamId());
            } catch (SQLException e) {
                System.err.println("Cannot set unredeemed advancement " + key + " to team " + pro.getTeamId() + ':');
                e.printStackTrace();
                return new Result(e);
            } catch (Exception e) {
                return new Result(e);
            }
            return Result.SUCCESSFUL;
        });
    }

    /**
     * Redeem the specified advancement for the provided player.
     *
     * @param key The advancement key.
     * @param uuid The {@link UUID} of the player.
     * @return A {@link CompletableFuture} which provides the {@link Result} of the operation.
     * @throws UserNotLoadedException If the player was not loaded into the cache.
     * @see UltimateAdvancementAPI#unsetUnredeemed(Advancement, UUID, Consumer)
     */
    @NotNull
    public CompletableFuture<Result> unsetUnredeemed(@NotNull AdvancementKey key, @NotNull UUID uuid) throws UserNotLoadedException {
        return unsetUnredeemed(key, getTeamProgression(uuid));
    }

    /**
     * Redeem the specified advancement for the provided team.
     *
     * @param key The advancement key.
     * @param pro The {@link TeamProgression} of the team.
     * @return A {@link CompletableFuture} which provides the {@link Result} of the operation.
     */
    @NotNull
    public CompletableFuture<Result> unsetUnredeemed(@NotNull AdvancementKey key, @NotNull TeamProgression pro) {
        Preconditions.checkNotNull(key, "AdvancementKey is null.");
        validateTeamProgression(pro);
        return CompletableFuture.supplyAsync(() -> {
            try {
                database.unsetUnredeemed(key, pro.getTeamId());
            } catch (SQLException e) {
                System.err.println("Cannot set unredeemed advancement " + key + " to team " + pro.getTeamId() + ':');
                e.printStackTrace();
                return new Result(e);
            } catch (Exception e) {
                return new Result(e);
            }
            return Result.SUCCESSFUL;
        });
    }

    /**
     * Gets the in-database stored name of the provided player.
     *
     * @param uuid The {@link UUID} of the player.
     * @return A {@link CompletableFuture}&lt;{@link ObjectResult}&gt; which provides the stored name of the player.
     * @see UltimateAdvancementAPI#getStoredPlayerName(UUID, Consumer)
     */
    @NotNull
    public CompletableFuture<ObjectResult<@NotNull String>> getStoredPlayerName(@NotNull UUID uuid) {
        Preconditions.checkNotNull(uuid, "UUID is null.");
        return CompletableFuture.supplyAsync(() -> {
            try {
                return new ObjectResult<>(database.getPlayerName(uuid));
            } catch (SQLException e) {
                System.err.println("Cannot fetch player name of " + uuid + ':');
                e.printStackTrace();
                return new ObjectResult<>(e);
            } catch (Exception e) {
                return new ObjectResult<>(e);
            }
        });
    }

    /**
     * Loads the provided player from the database into the caching system.
     * <p>Different things happens based on the specified {@link CacheFreeingOption}:
     * <ul>
     *     <li><strong>{@link CacheFreeingOption#DONT_CACHE()}:</strong> the player isn't loaded in the caching system, but loads and returns only the player team's {@link TeamProgression};</li>
     *     <li><strong>{@link CacheFreeingOption#AUTOMATIC(Plugin, long)}:</strong> the player is loaded for a certain amount of ticks;</li>
     *     <li><strong>{@link CacheFreeingOption#MANUAL(Plugin)}:</strong> the player is loaded and kept until {@link #unloadOfflinePlayer(UUID, Plugin)} is called.</li>
     * </ul>
     *
     * @param uuid The {@link UUID} of the player to load.
     * @param option The chosen {@link CacheFreeingOption}.
     * @return A {@link CompletableFuture}&lt;{@link ObjectResult}&gt; which provides the player team's {@link TeamProgression}.
     * @see UltimateAdvancementAPI#loadOfflinePlayer(UUID, CacheFreeingOption, Consumer)
     */
    @NotNull
    public synchronized CompletableFuture<ObjectResult<@NotNull TeamProgression>> loadOfflinePlayer(@NotNull UUID uuid, @NotNull CacheFreeingOption option) {
        Preconditions.checkNotNull(uuid, "UUID is null.");
        Preconditions.checkNotNull(option, "CacheFreeingOption is null.");
        TeamProgression pro = progressionCache.get(uuid);
        if (pro != null) {
            handleCacheFreeingOption(uuid, null, option); // Handle requests
            return CompletableFuture.completedFuture(new ObjectResult<>(pro));
        }
        pro = searchTeamProgressionDeeply(uuid);
        if (pro != null) {
            handleCacheFreeingOption(uuid, pro, option); // Direct caching and handle requests
            return CompletableFuture.completedFuture(new ObjectResult<>(pro));
        }
        return CompletableFuture.supplyAsync(() -> {
            TeamProgression t;
            try {
                t = database.loadUUID(uuid);
            } catch (SQLException e) {
                System.err.println("Cannot load offline player " + uuid + ':');
                e.printStackTrace();
                return new ObjectResult<>(e);
            } catch (Exception e) {
                return new ObjectResult<>(e);
            }
            if (option.option != Option.DONT_CACHE) {
                t.inCache.set(true); // Set TeamProgression valid before it becomes visible in the cache
            }
            handleCacheFreeingOption(uuid, t, option); // Direct caching and handle requests
            if (option.option != Option.DONT_CACHE) {
                callEventCatchingExceptions(new AsyncTeamLoadEvent(t));
                runSync(main, () -> callEventCatchingExceptions(new TeamLoadEvent(t)));
            }
            return new ObjectResult<>(t);
        });
    }

    private void handleCacheFreeingOption(@NotNull UUID uuid, @Nullable TeamProgression pro, @NotNull CacheFreeingOption option) {
        switch (option.option) {
            case AUTOMATIC -> {
                runSync(main, option.ticks, () -> internalUnloadOfflinePlayer(uuid, option.requester, true));
                addCachingRequest(uuid, pro, option, true);
            }
            case MANUAL -> addCachingRequest(uuid, pro, option, false);
        }
    }

    // TeamProgression == null iff it doesn't need to be stored (since it is already stored)
    private synchronized void addCachingRequest(@NotNull UUID uuid, @Nullable TeamProgression pro, @NotNull CacheFreeingOption option, boolean auto) {
        TempUserMetadata meta = tempLoaded.computeIfAbsent(uuid, TempUserMetadata::new);
        meta.addRequest(option.requester, auto);
        if (pro != null) {
            progressionCache.put(uuid, pro);
        }
    }

    /**
     * Returns whether at least one loading request is currently active for the specified player.
     *
     * @param uuid The {@link UUID} of the player.
     * @return Whether at least one loading request for the specified player is currently active.
     */
    @Contract(pure = true, value = "null -> false")
    public synchronized boolean isOfflinePlayerLoaded(UUID uuid) {
        return tempLoaded.containsKey(uuid);
    }

    /**
     * Returns whether at least one loading request, done by the provided plugin, is currently active for the specified player.
     *
     * @param uuid The {@link UUID} of the player.
     * @param requester The plugin which requested the loading.
     * @return Whether at least one loading request, done by the provided plugin, for the specified player is currently active.
     * @see UltimateAdvancementAPI#isOfflinePlayerLoaded(UUID)
     */
    @Contract(pure = true, value = "null, null -> false; null, !null -> false; !null, null -> false")
    public synchronized boolean isOfflinePlayerLoaded(UUID uuid, Plugin requester) {
        TempUserMetadata t = tempLoaded.get(uuid);
        return t != null && Integer.compareUnsigned(t.getRequests(requester), 0) > 0;
    }

    /**
     * Unloads the provided player from the caching system.
     * <p>Note that this method will only unload players loaded with {@link CacheFreeingOption#MANUAL(Plugin)}.
     *
     * @param uuid The {@link UUID} of the player to unload.
     * @param requester The plugin which requested the loading.
     * @see UltimateAdvancementAPI#unloadOfflinePlayer(UUID)
     */
    public void unloadOfflinePlayer(@NotNull UUID uuid, @NotNull Plugin requester) {
        internalUnloadOfflinePlayer(uuid, requester, false);
    }

    private synchronized void internalUnloadOfflinePlayer(@NotNull UUID uuid, @NotNull Plugin requester, boolean auto) {
        Preconditions.checkNotNull(uuid, "UUID is null.");
        Preconditions.checkNotNull(requester, "Plugin is null.");
        TempUserMetadata meta = tempLoaded.get(uuid);
        if (meta != null) {
            meta.removeRequest(requester, auto);
            if (meta.canBeRemoved()) {
                tempLoaded.remove(uuid);
                if (!meta.isOnline) {
                    TeamProgression t = progressionCache.remove(uuid);
                    if (t != null && t.noMemberMatch(progressionCache::containsKey)) {
                        t.inCache.set(false); // Invalidate TeamProgression
                        callEventCatchingExceptions(new AsyncTeamUnloadEvent(t));
                        if (Bukkit.isPrimaryThread()) {
                            callEventCatchingExceptions(new TeamUnloadEvent(t));
                        } else {
                            runSync(main, () -> callEventCatchingExceptions(new TeamUnloadEvent(t)));
                        }
                    }
                }
            }
        }
    }

    private static <E extends Event> void callEventCatchingExceptions(E event) {
        try {
            Bukkit.getPluginManager().callEvent(event);
        } catch (Exception exception) {
            exception.printStackTrace();
        }
    }

    private static final class TempUserMetadata {

        // Integer format: first 16 bits for automatic requests count and 16 bits for plugin requests count
        final Map<Plugin, Integer> pluginRequests = new HashMap<>();
        boolean isOnline;

        public TempUserMetadata(UUID uuid) {
            this.isOnline = Bukkit.getPlayer(uuid) != null;
        }

        public void addRequest(@NotNull Plugin plugin, boolean auto) {
            pluginRequests.compute(plugin, (p, i) -> {
                if (i == null) {
                    i = 0;
                }
                return auto ? addAuto(i) : addManual(i);
            });
        }

        public void removeRequest(@NotNull Plugin plugin, boolean auto) {
            Integer i = pluginRequests.get(plugin);
            if (i != null) {
                i = auto ? removeAuto(i) : removeManual(i);
                if (Integer.compareUnsigned(i, 0) <= 0) {
                    pluginRequests.remove(plugin);
                } else {
                    pluginRequests.put(plugin, i);
                }
            }
        }

        public int getRequests(@NotNull Plugin plugin) {
            return pluginRequests.getOrDefault(plugin, 0);
        }

        public int getAuto(@NotNull Plugin plugin) {
            return getRequests(plugin) >>> 16;
        }

        public int getManual(@NotNull Plugin plugin) {
            return getRequests(plugin) & 0xFFFF;
        }

        public boolean canBeRemoved() {
            return pluginRequests.isEmpty();
        }

        private int addAuto(int i) {
            char tmp = (char) (i >>> 16);
            if (tmp == Character.MAX_VALUE) {
                throw new RuntimeException("Max per-plugin automatic simultaneous requests amount exceeded.");
            }
            return ((tmp + 1) << 16) | (i & 0xFFFF);
        }

        private int addManual(int i) {
            char tmp = (char) (i & 0xFFFF);
            if (tmp == Character.MAX_VALUE) {
                throw new RuntimeException("Max per-plugin manual simultaneous requests amount exceeded.");
            }
            return (tmp + 1) | (i & 0xFFFF0000);
        }

        private int removeAuto(int i) {
            char tmp = (char) (i >>> 16);
            return tmp == 0 ? (i & 0xFFFF) : ((tmp - 1) << 16) | (i & 0xFFFF);
        }

        private int removeManual(int i) {
            char tmp = (char) (i & 0xFFFF);
            return tmp == 0 ? (i & 0xFFFF0000) : (tmp - 1) | (i & 0xFFFF0000);
        }

        @Override
        public String toString() {
            return "TempUserMetadata{" +
                "pluginRequests=" + pluginRequests +
                ", isOnline=" + isOnline +
                '}';
        }
    }
}
