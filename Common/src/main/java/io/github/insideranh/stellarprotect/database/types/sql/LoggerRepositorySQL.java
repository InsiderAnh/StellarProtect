package io.github.insideranh.stellarprotect.database.types.sql;

import com.google.common.util.concurrent.ListeningExecutorService;
import com.google.common.util.concurrent.MoreExecutors;
import io.github.insideranh.stellarprotect.StellarProtect;
import io.github.insideranh.stellarprotect.arguments.DatabaseFilters;
import io.github.insideranh.stellarprotect.arguments.RadiusArg;
import io.github.insideranh.stellarprotect.arguments.TimeArg;
import io.github.insideranh.stellarprotect.arguments.UsersArg;
import io.github.insideranh.stellarprotect.cache.LoggerCache;
import io.github.insideranh.stellarprotect.cache.PlayerCache;
import io.github.insideranh.stellarprotect.cache.keys.LocationCache;
import io.github.insideranh.stellarprotect.callback.CallbackLookup;
import io.github.insideranh.stellarprotect.database.entries.LogEntry;
import io.github.insideranh.stellarprotect.database.entries.items.ItemLogEntry;
import io.github.insideranh.stellarprotect.database.entries.players.PlayerTransactionEntry;
import io.github.insideranh.stellarprotect.database.repositories.LoggerRepository;
import io.github.insideranh.stellarprotect.database.types.factory.LogEntryFactory;
import io.github.insideranh.stellarprotect.enums.ActionType;
import io.github.insideranh.stellarprotect.items.ItemTemplate;
import io.github.insideranh.stellarprotect.utils.Debugger;
import io.github.insideranh.stellarprotect.utils.WorldUtils;
import lombok.NonNull;
import org.bukkit.Location;
import org.bukkit.inventory.ItemStack;

import javax.annotation.Nullable;
import java.sql.*;
import java.util.*;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.stream.Collectors;

public class LoggerRepositorySQL implements LoggerRepository {

    private final StellarProtect stellarProtect = StellarProtect.getInstance();
    private final Connection connection;

    public LoggerRepositorySQL(Connection connection) {
        this.connection = connection;
    }

    @Override
    public void clearOldLogs() {
        Debugger.debugLog("Clearing old logs...");
        stellarProtect.getExecutor().execute(() -> {
            int daysToKeep = stellarProtect.getConfigManager().getDaysToKeepLogs();
            long expirationTime = System.currentTimeMillis() - (daysToKeep * 24L * 60L * 60L * 1000L);

            synchronized (connection) {
                try (PreparedStatement stmt = connection.prepareStatement(
                        "DELETE FROM " + stellarProtect.getConfigManager().getTablesLogEntries() + " WHERE created_at <= ?"
                )) {

                    stmt.setLong(1, expirationTime);
                    int deleted = stmt.executeUpdate();

                    if (deleted > 0) {
                        Debugger.debugLog("Cleared " + deleted + " old logs from the database.");
                    } else {
                        Debugger.debugLog("No old logs found to delete.");
                    }
                } catch (SQLException e) {
                    stellarProtect.getLogger().log(Level.SEVERE, "Failed to clear old logs.", e);
                }
            }
        });
    }

    @Override
    public void purgeLogs(@NonNull DatabaseFilters databaseFilters, Consumer<Long> onFinished) {
        long start = System.currentTimeMillis();
        Debugger.debugSave("Purging logs...");

        ListeningExecutorService executor = MoreExecutors.listeningDecorator(
                new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(1024))
        );

        executor.execute(() -> {
            try {
                TimeArg timeArg = databaseFilters.getTimeFilter();
                RadiusArg radiusArg = databaseFilters.getRadiusFilter();
                UsersArg usersArg = databaseFilters.getUserFilters();
                List<Integer> actionTypes = databaseFilters.getActionTypesFilter();

                List<String> whereConditions = new ArrayList<>();
                List<Object> parameters = new ArrayList<>();

                if (timeArg != null) {
                    whereConditions.add("created_at BETWEEN ? AND ?");
                    parameters.add(timeArg.getStart());
                    parameters.add(timeArg.getEnd());
                }

                if (radiusArg != null) {
                    whereConditions.add("x BETWEEN ? AND ?");
                    whereConditions.add("y BETWEEN ? AND ?");
                    whereConditions.add("z BETWEEN ? AND ?");
                    parameters.add(radiusArg.getMinX());
                    parameters.add(radiusArg.getMaxX());
                    parameters.add(radiusArg.getMinY());
                    parameters.add(radiusArg.getMaxY());
                    parameters.add(radiusArg.getMinZ());
                    parameters.add(radiusArg.getMaxZ());
                }

                if (usersArg != null && usersArg.getUserIds() != null && !usersArg.getUserIds().isEmpty()) {
                    String placeholders = usersArg.getUserIds().stream()
                            .map(id -> "?")
                            .collect(Collectors.joining(","));
                    whereConditions.add("player_id IN (" + placeholders + ")");
                    parameters.addAll(usersArg.getUserIds());
                }

                if (actionTypes != null && !actionTypes.isEmpty()) {
                    String placeholders = actionTypes.stream()
                            .map(type -> "?")
                            .collect(Collectors.joining(","));
                    whereConditions.add("action_type IN (" + placeholders + ")");
                    parameters.addAll(actionTypes);
                }

                String whereClause = whereConditions.isEmpty() ? "" : "WHERE " + String.join(" AND ", whereConditions);

                String sql = "DELETE FROM " + stellarProtect.getConfigManager().getTablesLogEntries() + " " + whereClause;

                synchronized (connection) {
                    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
                        for (int i = 0; i < parameters.size(); i++) {
                            Object param = parameters.get(i);
                            if (param instanceof Long) {
                                stmt.setLong(i + 1, (Long) param);
                            } else if (param instanceof Double) {
                                stmt.setDouble(i + 1, (Double) param);
                            } else if (param instanceof Integer) {
                                stmt.setInt(i + 1, (Integer) param);
                            } else {
                                stmt.setObject(i + 1, param);
                            }
                        }

                        int deleted = stmt.executeUpdate();
                        long ms = System.currentTimeMillis() - start;

                        if (deleted > 0) {
                            Debugger.debugSave("Purged " + deleted + " logs in " + ms + "ms");
                        } else {
                            Debugger.debugSave("No logs found to delete.");
                        }

                        onFinished.accept(ms);
                    }
                }
            } catch (SQLException e) {
                stellarProtect.getLogger().log(Level.SEVERE, "Failed to purge logs.", e);
            }
        });
        executor.shutdown();
    }

    @Override
    public void save(List<LogEntry> logEntries) {
        long start = System.currentTimeMillis();
        Debugger.debugSave("Saving log entries...");

        stellarProtect.getExecutor().execute(() -> {
            synchronized (connection) {
                try {
                    connection.setAutoCommit(false);

                    try (PreparedStatement playerStmt = connection.prepareStatement(
                            "INSERT INTO " + stellarProtect.getConfigManager().getTablesLogEntries() + " (player_id, world_id, x, y, z, action_type, restored, extra_json, created_at, block_id, old_block_id, item_id, amount, entity_type, chunk_key) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
                            , Statement.RETURN_GENERATED_KEYS)) {
                        for (LogEntry playerLog : logEntries) {
                            String extraJson = playerLog.toSaveJson();

                            playerStmt.setLong(1, playerLog.getPlayerId());
                            playerStmt.setInt(2, playerLog.getWorldId());
                            playerStmt.setDouble(3, playerLog.getX());
                            playerStmt.setDouble(4, playerLog.getY());
                            playerStmt.setDouble(5, playerLog.getZ());
                            playerStmt.setInt(6, playerLog.getActionType());
                            playerStmt.setByte(7, playerLog.getRestored());
                            playerStmt.setString(8, extraJson);
                            playerStmt.setLong(9, playerLog.getCreatedAt());
                            if (playerLog.getBlockId() != null) playerStmt.setInt(10, playerLog.getBlockId());
                            else playerStmt.setNull(10, java.sql.Types.INTEGER);
                            if (playerLog.getOldBlockId() != null) playerStmt.setInt(11, playerLog.getOldBlockId());
                            else playerStmt.setNull(11, java.sql.Types.INTEGER);
                            if (playerLog.getItemId() != null) playerStmt.setLong(12, playerLog.getItemId());
                            else playerStmt.setNull(12, java.sql.Types.BIGINT);
                            playerStmt.setInt(13, playerLog.getAmount() != null ? playerLog.getAmount() : 0);
                            String et = playerLog.getEntityType();
                            if (et != null && et.length() > 48) et = et.substring(0, 48);
                            playerStmt.setString(14, et);
                            if (playerLog.getChunkKey() != null) playerStmt.setLong(15, playerLog.getChunkKey());
                            else playerStmt.setNull(15, java.sql.Types.BIGINT);
                            playerStmt.addBatch();
                        }

                        playerStmt.executeBatch();
                        connection.commit();

                        try {
                            ResultSet generatedKeys = playerStmt.getGeneratedKeys();
                            Map<PlayerTransactionEntry, Long> txnEntries = new HashMap<>();
                            int idx = 0;
                            while (generatedKeys != null && generatedKeys.next()) {
                                long logId = generatedKeys.getLong(1);
                                if (idx < logEntries.size()) {
                                    LogEntry le = logEntries.get(idx);
                                    if (le instanceof PlayerTransactionEntry) {
                                        txnEntries.put((PlayerTransactionEntry) le, logId);
                                    }
                                }
                                idx++;
                            }
                            if (!txnEntries.isEmpty()) {
                                saveInventoryTxns(txnEntries);
                                connection.commit();
                            }
                        } catch (Throwable t) {
                            Debugger.debugSave("Generated keys skipped for SQLite batch: " + t.getMessage());
                        }

                        Debugger.debugSave("Saved " + logEntries.size() + " log entries in " + (System.currentTimeMillis() - start) + "ms");
                    } catch (Exception e) {
                        if (!connection.getAutoCommit()) {
                            try {
                                connection.rollback();
                            } catch (SQLException rollbackEx) {
                                stellarProtect.getLogger().log(Level.WARNING, "Failed to rollback SQLite log batch: " + rollbackEx.getMessage());
                            }
                        }
                        stellarProtect.getLogger().log(Level.SEVERE, "Failed to save log entries to SQLite: " + e.getMessage(), e);
                    } finally {
                        try {
                            if (!connection.getAutoCommit()) {
                                connection.setAutoCommit(true);
                            }
                        } catch (SQLException autoCommitEx) {
                            stellarProtect.getLogger().log(Level.WARNING, "Failed to restore SQLite auto-commit: " + autoCommitEx.getMessage());
                        }
                    }

                } catch (Exception e) {
                    stellarProtect.getLogger().log(Level.SEVERE, "Database connection error saving log entries: " + e.getMessage(), e);
                }
            }
        });
    }

    private void saveInventoryTxns(Map<PlayerTransactionEntry, Long> txnEntries) {
        if (txnEntries.isEmpty()) return;
        try (PreparedStatement stmt = connection.prepareStatement(
                "INSERT INTO " + stellarProtect.getConfigManager().getTablesPrefix() + "inv_txns (log_entry_id, item_id, amount_delta, is_added) VALUES (?, ?, ?, ?)"
        )) {
            for (Map.Entry<PlayerTransactionEntry, Long> e : txnEntries.entrySet()) {
                long logId = e.getValue();
                for (Map.Entry<Long, Integer> a : e.getKey().getAdded().entrySet()) {
                    stmt.setLong(1, logId);
                    stmt.setLong(2, a.getKey());
                    stmt.setInt(3, a.getValue());
                    stmt.setBoolean(4, true);
                    stmt.addBatch();
                }
                for (Map.Entry<Long, Integer> r : e.getKey().getRemoved().entrySet()) {
                    stmt.setLong(1, logId);
                    stmt.setLong(2, r.getKey());
                    stmt.setInt(3, r.getValue());
                    stmt.setBoolean(4, false);
                    stmt.addBatch();
                }
            }
            stmt.executeBatch();
        } catch (SQLException ignored) {
        }
    }

    @Override
    public void update(List<LogEntry> logEntries) {
        long start = System.currentTimeMillis();
        Debugger.debugSave("Updating log entries...");

        stellarProtect.getExecutor().execute(() -> {
            synchronized (connection) {
                try {
                    connection.setAutoCommit(false);

                    try (PreparedStatement playerStmt = connection.prepareStatement(
                            "UPDATE " + stellarProtect.getConfigManager().getTablesLogEntries() + " SET restored = ? WHERE id = ?"
                    )) {
                        for (LogEntry playerLog : logEntries) {
                            playerStmt.setByte(1, playerLog.getRestored());
                            playerStmt.setLong(2, playerLog.getId());
                            playerStmt.addBatch();
                        }

                        playerStmt.executeBatch();
                        connection.commit();
                    } catch (Exception e) {
                        if (!connection.getAutoCommit()) {
                            try {
                                connection.rollback();
                            } catch (SQLException rollbackEx) {
                                Debugger.debugSave("Failed to rollback update in SQLite: " + rollbackEx.getMessage());
                            }
                        }
                        Debugger.debugSave("Failed to update log entries: " + e.getMessage());
                    } finally {
                        try {
                            if (!connection.getAutoCommit()) {
                                connection.setAutoCommit(true);
                            }
                        } catch (SQLException autoCommitEx) {
                            Debugger.debugSave("Failed to restore autoCommit after update: " + autoCommitEx.getMessage());
                        }
                    }

                } catch (Exception e) {
                    Debugger.debugSave("Failed to update log entries: " + e.getMessage());
                }
            }

            Debugger.debugSave("Updated " + logEntries.size() + " log entries in " + (System.currentTimeMillis() - start) + "ms");
        });
    }

    @Override
    public CompletableFuture<CallbackLookup<List<ItemLogEntry>, Long>> getChestTransactions(@NonNull Location location, int skip, int limit) {
        return CompletableFuture.supplyAsync(() -> {
            List<PlayerTransactionEntry> cachedTxns = LoggerCache.getChestTransactionEntries(location);
            long dbTotalTxns = countLogsFromDB(location, ActionType.INVENTORY_TRANSACTION);

            int fetchLimit = Math.min(Math.max(500, skip + limit + cachedTxns.size()), 5000);
            CallbackLookup<Set<LogEntry>, Long> dbLookup = queryLogsFromDB(location, 0, fetchLimit, ActionType.INVENTORY_TRANSACTION);

            List<PlayerTransactionEntry> dbTxns = dbLookup.getLogs().stream()
                    .filter(PlayerTransactionEntry.class::isInstance)
                    .map(PlayerTransactionEntry.class::cast)
                    .collect(Collectors.toList());

            Map<String, PlayerTransactionEntry> mergedByKey = new LinkedHashMap<>();
            for (PlayerTransactionEntry entry : cachedTxns) {
                mergedByKey.putIfAbsent(logIdentityKey(entry), entry);
            }
            for (PlayerTransactionEntry entry : dbTxns) {
                mergedByKey.putIfAbsent(logIdentityKey(entry), entry);
            }

            List<PlayerTransactionEntry> mergedTxns = new ArrayList<>(mergedByKey.values());
            mergedTxns.sort(Comparator.comparingLong(LogEntry::getCreatedAt).reversed());

            List<ItemLogEntry> allItems = new ArrayList<>();
            for (PlayerTransactionEntry transaction : mergedTxns) {
                for (Map.Entry<Long, Integer> addedEntry : transaction.getAdded().entrySet()) {
                    if (addedEntry.getKey() == null || addedEntry.getKey() <= 0) continue;
                    ItemTemplate itemTemplate = stellarProtect.getItemsManager().getItemTemplate(addedEntry.getKey());
                    if (itemTemplate == null) continue;
                    ItemStack item = itemTemplate.getBukkitItem();
                    if (item == null || item.getType() == org.bukkit.Material.AIR) continue;
                    allItems.add(new ItemLogEntry(item, transaction.getPlayerId(), addedEntry.getValue(), true, transaction.getCreatedAt()));
                }
                for (Map.Entry<Long, Integer> removedEntry : transaction.getRemoved().entrySet()) {
                    if (removedEntry.getKey() == null || removedEntry.getKey() <= 0) continue;
                    ItemTemplate itemTemplate = stellarProtect.getItemsManager().getItemTemplate(removedEntry.getKey());
                    if (itemTemplate == null) continue;
                    ItemStack item = itemTemplate.getBukkitItem();
                    if (item == null || item.getType() == org.bukkit.Material.AIR) continue;
                    allItems.add(new ItemLogEntry(item, transaction.getPlayerId(), removedEntry.getValue(), false, transaction.getCreatedAt()));
                }
            }

            long extraUnfetchedTxns = Math.max(0L, dbTotalTxns - dbTxns.size());
            long totalItems = allItems.size() + extraUnfetchedTxns;

            if (skip >= allItems.size()) {
                return new CallbackLookup<>(Collections.emptyList(), totalItems);
            }
            int end = Math.min(skip + limit, allItems.size());
            List<ItemLogEntry> result = new ArrayList<>(allItems.subList(skip, end));

            Debugger.debugLog("getChestTransactions: cachedTxns=" + cachedTxns.size() + ", dbTxns=" + dbTxns.size() + ", totalItems=" + totalItems + ", result=" + result.size());
            return new CallbackLookup<>(result, totalItems);
        }, stellarProtect.getLookupExecutor());
    }

    private String createItemKey(ItemStack item) {
        return item.getType() + ":" + item.getDurability() + ":" + (item.hasItemMeta() ? item.getItemMeta().toString() : "null");
    }

    @Override
    public CompletableFuture<CallbackLookup<Map<LocationCache, Set<LogEntry>>, Long>> getLogs(@NonNull DatabaseFilters databaseFilters, boolean ignoreCache, int skip, int limit) {
        return CompletableFuture.supplyAsync(() -> {
            List<LogEntry> cachedLogs = ignoreCache ? Collections.emptyList() : LoggerCache.getLogs(databaseFilters, skip, limit)
                    .stream()
                    .sorted(Comparator.comparingLong(LogEntry::getCreatedAt).reversed())
                    .collect(Collectors.toList());

            Map<LocationCache, Set<LogEntry>> groupedResults = cachedLogs.stream()
                    .collect(Collectors.groupingBy(
                            LocationCache::of,
                            LinkedHashMap::new,
                            Collectors.toCollection(LinkedHashSet::new)
                    ));

            int remaining = limit - cachedLogs.size();

            if (remaining > 0) {
                int dbSkip = skip + cachedLogs.size();

                CallbackLookup<Map<LocationCache, Set<LogEntry>>, Long> dbLookup = queryLogsFromDB(databaseFilters, dbSkip, remaining);

                List<LogEntry> dbLogs = dbLookup.getLogs().values().stream()
                        .flatMap(Set::stream)
                        .filter(log -> cachedLogs.stream().noneMatch(c -> c.equals(log)))
                        .sorted(Comparator.comparingLong(LogEntry::getCreatedAt).reversed())
                        .limit(remaining)
                        .collect(Collectors.toList());

                Map<LocationCache, Set<LogEntry>> dbGrouped = dbLogs.stream()
                        .collect(Collectors.groupingBy(
                                LocationCache::of,
                                LinkedHashMap::new,
                                Collectors.toCollection(LinkedHashSet::new)
                        ));

                dbGrouped.forEach((location, logs) ->
                        groupedResults.merge(location, logs, (existing, newLogs) -> {
                            existing.addAll(newLogs);
                            return existing;
                        })
                );

                long totalCount = Math.max(dbLookup.getTotal(), (long) cachedLogs.size());
                int displayedCount = groupedResults.values().stream().mapToInt(Set::size).sum();
                totalCount = Math.max(totalCount, (long) (skip + displayedCount));
                return new CallbackLookup<>(groupedResults, totalCount);
            }

            long total = Math.max(countLogs(databaseFilters), (long) cachedLogs.size());
            int displayedCount = groupedResults.values().stream().mapToInt(Set::size).sum();
            total = Math.max(total, (long) (skip + displayedCount));

            return new CallbackLookup<>(groupedResults, total);
        }, stellarProtect.getLookupExecutor());
    }

    private static String logIdentityKey(LogEntry log) {
        return log.getPlayerId() + ":" + log.getWorldId() + ":" + log.getX() + ":" + log.getY() + ":" + log.getZ() + ":" + log.getActionType() + ":" + log.getCreatedAt();
    }

    @Override
    public CompletableFuture<CallbackLookup<Set<LogEntry>, Long>> getLogs(@NonNull Location location, int skip, int limit) {
        return CompletableFuture.supplyAsync(() -> {
            List<LogEntry> allCachedLogs = LoggerCache.getLogs(LocationCache.of(location), 0, Integer.MAX_VALUE);
            long dbTotalCount = countLogsFromDB(location, null);

            if (allCachedLogs.isEmpty()) {
                if (dbTotalCount == 0) {
                    Debugger.debugLog("getLogs: cached=0, dbTotal=0, result=0");
                    return new CallbackLookup<>(Collections.emptySet(), 0L);
                }
                CallbackLookup<Set<LogEntry>, Long> dbLookup = queryLogsFromDB(location, skip, limit, null);
                Set<LogEntry> result = new LinkedHashSet<>(dbLookup.getLogs());
                long total = Math.max(dbTotalCount, (long) (skip + result.size()));
                Debugger.debugLog("getLogs: cached=0, dbTotal=" + dbTotalCount + ", total=" + total + ", result=" + result.size());
                return new CallbackLookup<>(result, total);
            }

            int desiredWindow = skip + limit + allCachedLogs.size();
            if (desiredWindow > 5000) {
                int dbSkip = Math.max(0, skip - allCachedLogs.size());
                CallbackLookup<Set<LogEntry>, Long> dbLookup = queryLogsFromDB(location, dbSkip, limit, null);
                Set<LogEntry> result = new LinkedHashSet<>(dbLookup.getLogs());
                long total = Math.max(dbTotalCount, (long) (skip + result.size()));
                Debugger.debugLog("getLogs (deep): cached=" + allCachedLogs.size() + ", dbTotal=" + dbTotalCount + ", total=" + total + ", result=" + result.size());
                return new CallbackLookup<>(result, total);
            }

            CallbackLookup<Set<LogEntry>, Long> dbLookup = queryLogsFromDB(location, 0, desiredWindow, null);
            Set<LogEntry> dbLogs = dbLookup.getLogs();

            Map<String, LogEntry> mergedByKey = new LinkedHashMap<>();
            for (LogEntry cached : allCachedLogs) {
                mergedByKey.putIfAbsent(logIdentityKey(cached), cached);
            }

            Set<String> dbKeys = new HashSet<>(dbLogs.size() * 2 + 1);
            long oldestDbTime = Long.MAX_VALUE;
            for (LogEntry dbLog : dbLogs) {
                String key = logIdentityKey(dbLog);
                dbKeys.add(key);
                mergedByKey.putIfAbsent(key, dbLog);
                if (dbLog.getCreatedAt() < oldestDbTime) {
                    oldestDbTime = dbLog.getCreatedAt();
                }
            }

            boolean fetchedAllDb = dbLogs.size() < desiredWindow;
            long unflushedCount = 0;
            Set<String> countedCached = new HashSet<>();
            for (LogEntry cached : allCachedLogs) {
                String key = logIdentityKey(cached);
                if (countedCached.add(key) && !dbKeys.contains(key) && (fetchedAllDb || cached.getCreatedAt() >= oldestDbTime)) {
                    unflushedCount++;
                }
            }

            List<LogEntry> mergedList = new ArrayList<>(mergedByKey.values());
            mergedList.sort(Comparator.comparingLong(LogEntry::getCreatedAt).reversed());

            long totalCount = Math.max((long) mergedList.size(), dbTotalCount + unflushedCount);

            Set<LogEntry> result = new LinkedHashSet<>();
            if (skip < mergedList.size()) {
                int end = Math.min(skip + limit, mergedList.size());
                result.addAll(mergedList.subList(skip, end));
            }

            Debugger.debugLog("getLogs: cached=" + allCachedLogs.size() + ", dbTotal=" + dbTotalCount + ", unflushed=" + unflushedCount + ", total=" + totalCount + ", result=" + result.size());

            return new CallbackLookup<>(result, totalCount);
        }, stellarProtect.getLookupExecutor());
    }

    private long countLogsFromDB(Location location, @Nullable ActionType actionType) {
        int worldId = WorldUtils.getShortId(location.getWorld() != null ? location.getWorld().getName() : "world");
        int blockX = location.getBlockX();
        int blockY = location.getBlockY();
        int blockZ = location.getBlockZ();

        boolean isChestTxn = actionType == ActionType.INVENTORY_TRANSACTION;
        String countQuery;
        if (isChestTxn) {
            countQuery = "SELECT COUNT(*) FROM " + stellarProtect.getConfigManager().getTablesLogEntries() + " ple " +
                    "WHERE ple.world_id = ? " +
                    "AND ple.action_type = ? " +
                    "AND ple.y >= ? AND ple.y < ? " +
                    "AND ((ple.x >= ? AND ple.x < ? AND ple.z >= ? AND ple.z < ?) " +
                    "OR (ple.x >= ? AND ple.x < ? AND ple.z >= ? AND ple.z < ?))";
        } else {
            String actionTypeFilter = actionType != null ? " AND ple.action_type = ?" : "";
            countQuery = "SELECT COUNT(*) FROM " + stellarProtect.getConfigManager().getTablesLogEntries() + " ple " +
                    "WHERE ple.world_id = ? " +
                    "AND ple.x >= ? AND ple.x < ? " +
                    "AND ple.y >= ? AND ple.y < ? " +
                    "AND ple.z >= ? AND ple.z < ?" + actionTypeFilter;
        }

        synchronized (connection) {
            try (PreparedStatement countStmt = connection.prepareStatement(countQuery)) {
                if (isChestTxn) {
                    countStmt.setInt(1, worldId);
                    countStmt.setInt(2, actionType.getId());
                    countStmt.setDouble(3, blockY);
                    countStmt.setDouble(4, blockY + 1.0);
                    countStmt.setDouble(5, blockX - 1.0);
                    countStmt.setDouble(6, blockX + 2.0);
                    countStmt.setDouble(7, blockZ);
                    countStmt.setDouble(8, blockZ + 1.0);
                    countStmt.setDouble(9, blockX);
                    countStmt.setDouble(10, blockX + 1.0);
                    countStmt.setDouble(11, blockZ - 1.0);
                    countStmt.setDouble(12, blockZ + 2.0);
                } else {
                    countStmt.setInt(1, worldId);
                    countStmt.setDouble(2, blockX);
                    countStmt.setDouble(3, blockX + 1.0);
                    countStmt.setDouble(4, blockY);
                    countStmt.setDouble(5, blockY + 1.0);
                    countStmt.setDouble(6, blockZ);
                    countStmt.setDouble(7, blockZ + 1.0);
                    if (actionType != null) {
                        countStmt.setInt(8, actionType.getId());
                    }
                }

                try (ResultSet resultSet = countStmt.executeQuery()) {
                    if (resultSet.next()) {
                        return resultSet.getLong(1);
                    }
                }
            } catch (SQLException e) {
                stellarProtect.getLogger().log(Level.SEVERE, "Error in countLogsFromDB", e);
            }
        }

        return 0;
    }

    private CallbackLookup<Set<LogEntry>, Long> queryLogsFromDB(Location location, int skip, int limit, @Nullable ActionType actionType) {
        Set<LogEntry> logs = new LinkedHashSet<>();

        int worldId = WorldUtils.getShortId(location.getWorld() != null ? location.getWorld().getName() : "world");
        int blockX = location.getBlockX();
        int blockY = location.getBlockY();
        int blockZ = location.getBlockZ();

        boolean isChestTxn = actionType == ActionType.INVENTORY_TRANSACTION;
        String dataQuery;
        if (isChestTxn) {
            dataQuery = "SELECT ple.*, p.name, p.uuid " +
                    "FROM " + stellarProtect.getConfigManager().getTablesLogEntries() + " ple " +
                    "LEFT JOIN " + stellarProtect.getConfigManager().getTablesPlayers() + " p ON ple.player_id = p.id " +
                    "WHERE ple.world_id = ? " +
                    "AND ple.action_type = ? " +
                    "AND ple.y >= ? AND ple.y < ? " +
                    "AND ((ple.x >= ? AND ple.x < ? AND ple.z >= ? AND ple.z < ?) " +
                    "OR (ple.x >= ? AND ple.x < ? AND ple.z >= ? AND ple.z < ?)) " +
                    "ORDER BY ple.created_at DESC " +
                    "LIMIT ? OFFSET ?";
        } else {
            String actionTypeFilter = actionType != null ? "AND ple.action_type = ? " : "";
            dataQuery = "SELECT ple.*, p.name, p.uuid " +
                    "FROM " + stellarProtect.getConfigManager().getTablesLogEntries() + " ple " +
                    "LEFT JOIN " + stellarProtect.getConfigManager().getTablesPlayers() + " p ON ple.player_id = p.id " +
                    "WHERE ple.world_id = ? " +
                    "AND ple.x >= ? AND ple.x < ? " +
                    "AND ple.y >= ? AND ple.y < ? " +
                    "AND ple.z >= ? AND ple.z < ? " + actionTypeFilter +
                    "ORDER BY ple.created_at DESC " +
                    "LIMIT ? OFFSET ?";
        }

        synchronized (connection) {
            try (PreparedStatement dataStmt = connection.prepareStatement(dataQuery)) {
                if (isChestTxn) {
                    dataStmt.setInt(1, worldId);
                    dataStmt.setInt(2, actionType.getId());
                    dataStmt.setDouble(3, blockY);
                    dataStmt.setDouble(4, blockY + 1.0);
                    dataStmt.setDouble(5, blockX - 1.0);
                    dataStmt.setDouble(6, blockX + 2.0);
                    dataStmt.setDouble(7, blockZ);
                    dataStmt.setDouble(8, blockZ + 1.0);
                    dataStmt.setDouble(9, blockX);
                    dataStmt.setDouble(10, blockX + 1.0);
                    dataStmt.setDouble(11, blockZ - 1.0);
                    dataStmt.setDouble(12, blockZ + 2.0);
                    dataStmt.setInt(13, limit);
                    dataStmt.setInt(14, skip);
                } else {
                    dataStmt.setInt(1, worldId);
                    dataStmt.setDouble(2, blockX);
                    dataStmt.setDouble(3, blockX + 1.0);
                    dataStmt.setDouble(4, blockY);
                    dataStmt.setDouble(5, blockY + 1.0);
                    dataStmt.setDouble(6, blockZ);
                    dataStmt.setDouble(7, blockZ + 1.0);
                    if (actionType != null) {
                        dataStmt.setInt(8, actionType.getId());
                        dataStmt.setInt(9, limit);
                        dataStmt.setInt(10, skip);
                    } else {
                        dataStmt.setInt(8, limit);
                        dataStmt.setInt(9, skip);
                    }
                }

                try (ResultSet rs = dataStmt.executeQuery()) {
                    while (rs.next()) {
                        long playerId = rs.getLong("player_id");
                        String playerName = rs.getString("name");
                        PlayerCache.cacheName(playerId, playerName);

                        logs.add(LogEntryFactory.fromDatabase(rs));
                    }
                }
            } catch (SQLException e) {
                stellarProtect.getLogger().log(Level.SEVERE, "Error in queryLogsFromDB", e);
            }
        }

        Debugger.debugLog("Loaded " + logs.size() + " logs from database.");

        return new CallbackLookup<>(logs, 0L);
    }

    private CallbackLookup<Map<LocationCache, Set<LogEntry>>, Long> queryLogsFromDB(DatabaseFilters databaseFilters, int skip, int limit) {
        Set<LogEntry> logs;

        QueryBuilder queryBuilder = buildBaseQuery(databaseFilters);

        String dataQuery = "SELECT ple.*, p.name, p.uuid " + queryBuilder.getDataQuery() +
                " ORDER BY ple.created_at DESC LIMIT ? OFFSET ?";

        String countQuery = "SELECT COUNT(*) " + queryBuilder.getCountQuery();

        long totalCount = executeCountQuery(countQuery, queryBuilder.getParameters());

        logs = executeDataQuery(dataQuery, queryBuilder.getParameters(), limit, skip);

        Debugger.debugLog("Loaded " + logs.size() + " logs from database. Total count: " + totalCount);

        Map<LocationCache, Set<LogEntry>> groupedLogs = logs.stream().collect(
                Collectors.groupingBy(
                        LocationCache::of,
                        LinkedHashMap::new,
                        Collectors.toCollection(LinkedHashSet::new)
                )
        );

        return new CallbackLookup<>(groupedLogs, totalCount);
    }

    public long countLogs(DatabaseFilters databaseFilters) {
        QueryBuilder queryBuilder = buildBaseQuery(databaseFilters);
        String countQuery = "SELECT COUNT(*) " + queryBuilder.getCountQuery();
        return executeCountQuery(countQuery, queryBuilder.getParameters());
    }

    private QueryBuilder buildBaseQuery(DatabaseFilters databaseFilters) {
        QueryBuilder queryBuilder = new QueryBuilder(
                stellarProtect.getConfigManager().getTablesLogEntries(),
                stellarProtect.getConfigManager().getTablesPlayers()
        )
                .addTimeFilter(databaseFilters.getTimeFilter())
                .addRadiusFilter(databaseFilters.getRadiusFilter())
                .addUsersFilter(databaseFilters.getUserFilters())
                .addAmountFilter(databaseFilters.getMinAmount(), databaseFilters.getMaxAmount())
                .addChunkFilter(databaseFilters.getChunkX(), databaseFilters.getChunkZ());

        queryBuilder.addCombinedIncludeFilters(
                databaseFilters.getAllIncludeFilters(),
                databaseFilters.getIncludeMaterialFilters(),
                databaseFilters.getIncludeBlockFilters(),
                databaseFilters.getIncludeEntityFilters()
        );

        queryBuilder.addCombinedExcludeFilters(
                databaseFilters.getAllExcludeFilters(),
                databaseFilters.getExcludeMaterialFilters(),
                databaseFilters.getExcludeBlockFilters(),
                databaseFilters.getExcludeEntityFilters()
        );

        return queryBuilder.addActionTypesFilter(databaseFilters.getActionTypesFilter());
    }

    private long executeCountQuery(String countQuery, List<Object> parameters) {
        synchronized (connection) {
            try (PreparedStatement countStmt = connection.prepareStatement(countQuery)) {
                setParameters(countStmt, parameters);

                try (ResultSet resultSet = countStmt.executeQuery()) {
                    if (resultSet.next()) {
                        return resultSet.getLong(1);
                    }
                }
            } catch (SQLException e) {
                stellarProtect.getLogger().log(Level.SEVERE, "Error in count query", e);
            }
        }
        return 0;
    }

    private Set<LogEntry> executeDataQuery(String dataQuery, List<Object> parameters, int limit, int skip) {
        Set<LogEntry> logs = new LinkedHashSet<>();

        synchronized (connection) {
            try (PreparedStatement dataStmt = connection.prepareStatement(dataQuery)) {
                List<Object> allParams = new ArrayList<>(parameters);
                allParams.add(limit);
                allParams.add(skip);

                setParameters(dataStmt, allParams);

                try (ResultSet rs = dataStmt.executeQuery()) {
                    while (rs.next()) {
                        long playerId = rs.getLong("player_id");
                        String playerName = rs.getString("name");

                        PlayerCache.cacheName(playerId, playerName);
                        logs.add(LogEntryFactory.fromDatabase(rs));
                    }
                }
            } catch (SQLException e) {
                stellarProtect.getLogger().log(Level.SEVERE, "Error in data query", e);
            }
        }

        return logs;
    }

    private void setParameters(PreparedStatement stmt, List<Object> parameters) throws SQLException {
        for (int i = 0; i < parameters.size(); i++) {
            Object param = parameters.get(i);
            if (param instanceof Long) {
                stmt.setLong(i + 1, (Long) param);
            } else if (param instanceof Double) {
                stmt.setDouble(i + 1, (Double) param);
            } else if (param instanceof Integer) {
                stmt.setInt(i + 1, (Integer) param);
            } else {
                stmt.setObject(i + 1, param);
            }
        }
    }

    private static class QueryBuilder {

        private final List<String> whereConditions = new ArrayList<>();
        private final List<Object> parameters = new ArrayList<>();
        private final String tablesLogEntries;
        private final String tablesPlayers;

        public QueryBuilder(String tablesLogEntries, String tablesPlayers) {
            this.tablesLogEntries = tablesLogEntries;
            this.tablesPlayers = tablesPlayers;
        }

        public QueryBuilder addTimeFilter(TimeArg timeArg) {
            if (timeArg != null) {
                whereConditions.add("ple.created_at BETWEEN ? AND ?");
                parameters.add(timeArg.getStart());
                parameters.add(timeArg.getEnd());
            }
            return this;
        }

        public QueryBuilder addRadiusFilter(RadiusArg radiusArg) {
            if (radiusArg != null) {
                if (radiusArg.getWorldId() != -1) {
                    whereConditions.add("ple.world_id = ?");
                    parameters.add(radiusArg.getWorldId());
                }
                whereConditions.add("ple.x >= ? AND ple.x <= ?");
                whereConditions.add("ple.y >= ? AND ple.y <= ?");
                whereConditions.add("ple.z >= ? AND ple.z <= ?");

                parameters.add(radiusArg.getMinX());
                parameters.add(radiusArg.getMaxX());
                parameters.add(radiusArg.getMinY());
                parameters.add(radiusArg.getMaxY());
                parameters.add(radiusArg.getMinZ());
                parameters.add(radiusArg.getMaxZ());
            }
            return this;
        }

        public QueryBuilder addCombinedIncludeFilters(List<Long> allIncludeFilters, List<Long> materialFilters, List<Long> blockFilters, List<String> entityFilters) {
            List<String> allIncludeConditions = new ArrayList<>();

            if (allIncludeFilters != null && !allIncludeFilters.isEmpty()) {
                for (Long wordId : allIncludeFilters) {
                    allIncludeConditions.add("(ple.block_id = ? OR ple.item_id = ?)");
                    parameters.add(wordId);
                    parameters.add(wordId);
                }
            }

            if (materialFilters != null && !materialFilters.isEmpty()) {
                for (Long wordId : materialFilters) {
                    allIncludeConditions.add("(ple.block_id = ? OR ple.item_id = ?)");
                    parameters.add(wordId);
                    parameters.add(wordId);
                }
            }

            if (blockFilters != null && !blockFilters.isEmpty()) {
                for (Long blockId : blockFilters) {
                    allIncludeConditions.add("(ple.block_id = ? OR ple.old_block_id = ?)");
                    parameters.add(blockId);
                    parameters.add(blockId);
                }
            }

            if (entityFilters != null && !entityFilters.isEmpty()) {
                for (String entityType : entityFilters) {
                    allIncludeConditions.add("ple.entity_type = ?");
                    parameters.add(entityType.toUpperCase(java.util.Locale.ROOT));
                }
            }

            if (!allIncludeConditions.isEmpty()) {
                whereConditions.add("(" + String.join(" OR ", allIncludeConditions) + ")");
            }

            return this;
        }

        public QueryBuilder addCombinedExcludeFilters(List<Long> allExcludeFilters, List<Long> materialFilters, List<Long> blockFilters, List<String> entityFilters) {
            List<String> allExcludeConditions = new ArrayList<>();

            if (allExcludeFilters != null && !allExcludeFilters.isEmpty()) {
                for (Long materialId : allExcludeFilters) {
                    allExcludeConditions.add("ple.block_id != ?");
                    allExcludeConditions.add("ple.item_id != ?");
                    parameters.add(materialId);
                    parameters.add(materialId);
                }
            }

            if (materialFilters != null && !materialFilters.isEmpty()) {
                for (Long materialId : materialFilters) {
                    allExcludeConditions.add("ple.block_id != ?");
                    allExcludeConditions.add("ple.item_id != ?");
                    parameters.add(materialId);
                    parameters.add(materialId);
                }
            }

            if (blockFilters != null && !blockFilters.isEmpty()) {
                for (Long blockId : blockFilters) {
                    allExcludeConditions.add("ple.block_id != ?");
                    allExcludeConditions.add("ple.old_block_id != ?");
                    parameters.add(blockId);
                    parameters.add(blockId);
                }
            }

            if (entityFilters != null && !entityFilters.isEmpty()) {
                for (String entityType : entityFilters) {
                    allExcludeConditions.add("ple.entity_type != ?");
                    parameters.add(entityType.toUpperCase(java.util.Locale.ROOT));
                }
            }

            if (!allExcludeConditions.isEmpty()) {
                whereConditions.add("(" + String.join(" AND ", allExcludeConditions) + ")");
            }

            return this;
        }

        public QueryBuilder addUsersFilter(UsersArg usersArg) {
            if (usersArg != null && usersArg.getUserIds() != null && !usersArg.getUserIds().isEmpty()) {
                String placeholders = usersArg.getUserIds().stream()
                        .map(id -> "?")
                        .collect(Collectors.joining(","));
                whereConditions.add("ple.player_id IN (" + placeholders + ")");
                parameters.addAll(usersArg.getUserIds());
            }
            return this;
        }

        public QueryBuilder addAmountFilter(Integer minAmount, Integer maxAmount) {
            if (minAmount != null) {
                whereConditions.add("ple.amount >= ?");
                parameters.add(minAmount);
            }
            if (maxAmount != null) {
                whereConditions.add("ple.amount <= ?");
                parameters.add(maxAmount);
            }
            return this;
        }

        public QueryBuilder addChunkFilter(Integer chunkX, Integer chunkZ) {
            if (chunkX != null && chunkZ != null) {
                whereConditions.add("ple.chunk_key = ?");
                long chunkKey = ((long) chunkX << 32) | (chunkZ & 0xFFFFFFFFL);
                parameters.add(chunkKey);
            }
            return this;
        }

        public QueryBuilder addActionTypesFilter(List<Integer> actionTypes) {
            if (actionTypes != null && !actionTypes.isEmpty()) {
                String placeholders = actionTypes.stream()
                        .map(type -> "?")
                        .collect(Collectors.joining(","));
                whereConditions.add("ple.action_type IN (" + placeholders + ")");
                parameters.addAll(actionTypes);
            }
            return this;
        }

        public String getCountQuery() {
            String whereClause = whereConditions.isEmpty() ? "" : " WHERE " + String.join(" AND ", whereConditions);
            return "FROM " + tablesLogEntries + " ple " + whereClause;
        }

        public String getDataQuery() {
            String whereClause = whereConditions.isEmpty() ? "" : " WHERE " + String.join(" AND ", whereConditions);
            return "FROM " + tablesLogEntries + " ple " +
                    "LEFT JOIN " + tablesPlayers + " p ON ple.player_id = p.id" + whereClause;
        }

        public List<Object> getParameters() {
            return new ArrayList<>(parameters);
        }
    }

}