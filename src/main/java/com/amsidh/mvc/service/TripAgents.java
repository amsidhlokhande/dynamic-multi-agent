package com.amsidh.mvc.service;

import com.amsidh.mvc.config.AgentProperties;
import com.amsidh.mvc.dto.*;
import com.amsidh.mvc.util.TripChecks;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

@Component
public class TripAgents {

    private static final int DEFAULT_RESEARCH_CACHE_MAX_ENTRIES = 256;
    private static final long DEFAULT_RESEARCH_CACHE_TTL_SECONDS = 900L;
    private static final long DEFAULT_COALESCE_WAIT_SECONDS = 60L;
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final HexFormat HEX = HexFormat.of();

    private final ChatClient researchClient;
    private final ChatClient budgetClient;
    private final ChatClient itineraryClient;
    private final ChatClient reviewClient;
    private final AgentProperties agentProperties;

    private final boolean researchCacheEnabled;
    private final int researchCacheMaxEntries;
    private final long researchCacheTtlNanos;
    private final long coalesceWaitMillis;
    private final LongSupplier nanoClock;

    private final Object cacheLock = new Object();
    private final LinkedHashMap<String, CacheEntry> researchCache;
    private final ConcurrentHashMap<String, CompletableFuture<ResearchResult>> inFlightResearch =
            new ConcurrentHashMap<>();

    private final AtomicLong cacheHits = new AtomicLong();
    private final AtomicLong cacheMisses = new AtomicLong();
    private final AtomicLong coalescedHits = new AtomicLong();

    public TripAgents(
            @Qualifier("researchClient")
            ChatClient researchClient,

            @Qualifier("budgetClient")
            ChatClient budgetClient,

            @Qualifier("itineraryClient")
            ChatClient itineraryClient,

            @Qualifier("reviewClient")
            ChatClient reviewClient,

            AgentProperties agentProperties
    ) {
        this(
                researchClient,
                budgetClient,
                itineraryClient,
                reviewClient,
                agentProperties,
                true,
                DEFAULT_RESEARCH_CACHE_MAX_ENTRIES,
                DEFAULT_RESEARCH_CACHE_TTL_SECONDS,
                DEFAULT_COALESCE_WAIT_SECONDS,
                System::nanoTime
        );
    }

    @Autowired
    public TripAgents(
            @Qualifier("researchClient")
            ChatClient researchClient,

            @Qualifier("budgetClient")
            ChatClient budgetClient,

            @Qualifier("itineraryClient")
            ChatClient itineraryClient,

            @Qualifier("reviewClient")
            ChatClient reviewClient,

            AgentProperties agentProperties,

            @Value("${trip.cache.research.enabled:true}")
            boolean researchCacheEnabled,

            @Value("${trip.cache.research.max-entries:256}")
            int researchCacheMaxEntries,

            @Value("${trip.cache.research.ttl-seconds:900}")
            long researchCacheTtlSeconds,

            @Value("${trip.cache.research.coalesce-wait-seconds:60}")
            long coalesceWaitSeconds
    ) {
        this(
                researchClient,
                budgetClient,
                itineraryClient,
                reviewClient,
                agentProperties,
                researchCacheEnabled,
                researchCacheMaxEntries,
                researchCacheTtlSeconds,
                coalesceWaitSeconds,
                System::nanoTime
        );
    }

    TripAgents(
            ChatClient researchClient,
            ChatClient budgetClient,
            ChatClient itineraryClient,
            ChatClient reviewClient,
            AgentProperties agentProperties,
            boolean researchCacheEnabled,
            int researchCacheMaxEntries,
            long researchCacheTtlSeconds,
            long coalesceWaitSeconds,
            LongSupplier nanoClock
    ) {
        this.researchClient = researchClient;
        this.budgetClient = budgetClient;
        this.itineraryClient = itineraryClient;
        this.reviewClient = reviewClient;
        this.agentProperties = agentProperties;
        this.researchCacheEnabled = researchCacheEnabled && researchCacheMaxEntries > 0 && researchCacheTtlSeconds > 0;
        this.researchCacheMaxEntries = Math.max(0, researchCacheMaxEntries);
        this.researchCacheTtlNanos = Duration.ofSeconds(Math.max(0L, researchCacheTtlSeconds)).toNanos();
        this.coalesceWaitMillis = Duration.ofSeconds(Math.max(1L, coalesceWaitSeconds)).toMillis();
        this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock must not be null");
        this.researchCache = new LinkedHashMap<>(Math.min(16, Math.max(1, researchCacheMaxEntries)), 0.75f, true);
    }

    public ResearchResult research(
            TripState state,
            String instructions
    ) {
        boolean cacheable = researchCacheEnabled && isInitialResearch(state);
        if (!cacheable) {
            return executeResearch(state, instructions);
        }

        String cacheKey = buildResearchCacheKey(state.request(), instructions);
        ResearchResult cached = getCachedResearch(cacheKey);
        if (cached != null) {
            cacheHits.incrementAndGet();
            return cached;
        }

        CompletableFuture<ResearchResult> promise = new CompletableFuture<>();
        CompletableFuture<ResearchResult> existing = inFlightResearch.putIfAbsent(cacheKey, promise);
        if (existing != null) {
            coalescedHits.incrementAndGet();
            return awaitInFlight(existing, cacheKey, state, instructions);
        }

        cacheMisses.incrementAndGet();
        try {
            // Re-check cache after winning leader slot in case previous leader just populated it.
            ResearchResult doubleChecked = getCachedResearch(cacheKey);
            if (doubleChecked != null) {
                cacheHits.incrementAndGet();
                promise.complete(doubleChecked);
                return doubleChecked;
            }
            ResearchResult immutable = immutableResearchCopy(executeResearch(state, instructions));
            putCachedResearch(cacheKey, immutable);
            promise.complete(immutable);
            return immutable;
        } catch (Throwable ex) {
            promise.completeExceptionally(ex);
            throw ex;
        } finally {
            inFlightResearch.remove(cacheKey, promise);
        }
    }

    private ResearchResult executeResearch(TripState state, String instructions) {
        ResearchResult result = required(
                researchClient.prompt()
                        .user(userSpec -> configureUserPrompt(
                                userSpec,
                                agentProperties.research(),
                                state,
                                instructions
                        ))
                        .call()
                        .entity(ResearchResult.class)
        );

        TripChecks.validateResearch(result);
        return result;
    }

    private ResearchResult awaitInFlight(
            CompletableFuture<ResearchResult> inFlight,
            String cacheKey,
            TripState state,
            String instructions
    ) {
        try {
            return inFlight.get(coalesceWaitMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for coalesced research call.", interrupted);
        } catch (TimeoutException timeout) {
            throw new IllegalStateException("Timed out waiting for coalesced research call.", timeout);
        } catch (CancellationException cancelled) {
            if (!Thread.currentThread().isInterrupted()) {
                return executeFallbackResearch(cacheKey, state, instructions);
            }
            throw new IllegalStateException("Coalesced research call was cancelled.", cancelled);
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause();
            // Do not leak a cancelled/timed-out leader's interruption to a healthy waiter.
            if (isCancellationOrInterruption(cause) && !Thread.currentThread().isInterrupted()) {
                return executeFallbackResearch(cacheKey, state, instructions);
            }
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException("Coalesced research call failed.", cause);
        }
    }

    private ResearchResult executeFallbackResearch(
            String cacheKey,
            TripState state,
            String instructions
    ) {
        ResearchResult cached = getCachedResearch(cacheKey);
        if (cached != null) {
            cacheHits.incrementAndGet();
            return cached;
        }
        ResearchResult immutable = immutableResearchCopy(executeResearch(state, instructions));
        putCachedResearch(cacheKey, immutable);
        return immutable;
    }

    private static boolean isCancellationOrInterruption(Throwable ex) {
        int depth = 0;
        for (Throwable current = ex; current != null && depth < 16; current = current.getCause(), depth++) {
            if (current instanceof InterruptedException || current instanceof CancellationException) {
                return true;
            }
        }
        return false;
    }

    public BudgetResult budget(
            TripState state,
            String instructions
    ) {
        ResearchResult research = Objects.requireNonNull(
                state.research(),
                "Research is required before budgeting."
        );

        BudgetProposal proposal = required(
                budgetClient.prompt()
                        .user(userSpec -> configureUserPrompt(
                                userSpec,
                                agentProperties.budget(),
                                state,
                                instructions
                        ))
                        .call()
                        .entity(BudgetProposal.class)
        );

        List<String> attractionIds = proposal.attractionIds();
        if (attractionIds == null || attractionIds.isEmpty()) {
            throw new IllegalArgumentException(
                    "Budget attraction IDs must be nonempty and unique."
            );
        }

        Set<String> seenIds = HashSet.newHashSet(attractionIds.size());
        for (String id : attractionIds) {
            if (id == null || id.isBlank() || !seenIds.add(id)) {
                throw new IllegalArgumentException(
                        "Budget attraction IDs must be nonempty and unique."
                );
            }
        }

        AccommodationOption accommodationOption = findAccommodation(research.accommodationOptions(), proposal.accommodationId());
        TransportOption transportOption = findTransport(research.transportOptions(), proposal.transportId());

        int days = state.request().numberOfDays();
        if (days < 1) {
            throw new IllegalArgumentException(
                    "Number of days must be at least 1."
            );
        }
        int nights = days - 1;
        int adults = state.request().effectiveAdults();
        int payingChildren = state.request().payingChildren();
        int rooms = TripChecks.calculateRooms(state.request());
        int vehicles = TripChecks.calculateVehicles(state.request(), transportOption);

        BigDecimal adultsBd = BigDecimal.valueOf(adults);
        BigDecimal payingChildrenBd = BigDecimal.valueOf(payingChildren);

        BigDecimal accommodationCost = accommodationOption
                .estimatedCostPerNight()
                .multiply(BigDecimal.valueOf(rooms))
                .multiply(BigDecimal.valueOf(nights));

        BigDecimal transportCost = transportOption
                .estimatedCostPerDay()
                .multiply(BigDecimal.valueOf(vehicles))
                .multiply(BigDecimal.valueOf(days));

        BigDecimal dailyFoodCost = research
                .estimatedFoodCostPerDay()
                .multiply(adultsBd)
                .add(research
                        .estimatedChildFoodCostPerDay()
                        .multiply(payingChildrenBd));
        BigDecimal foodCost = dailyFoodCost.multiply(BigDecimal.valueOf(days));

        // Index attractions once (O(N + M)) instead of linear scanning per selected ID (O(N * M)).
        List<AttractionOption> availableAttractions = research.attractions();
        Map<String, AttractionOption> attractionsById = HashMap.newHashMap(availableAttractions.size());
        for (AttractionOption option : availableAttractions) {
            attractionsById.put(option.id(), option);
        }

        BigDecimal activityCost = BigDecimal.ZERO;
        for (String id : attractionIds) {
            AttractionOption attraction = attractionsById.get(id);
            if (attraction == null) {
                throw new IllegalArgumentException(
                        "Unknown attraction ID: " + TripChecks.sanitizeForLog(id)
                );
            }

            BigDecimal attractionTotal = attraction
                    .estimatedEntryCost()
                    .multiply(adultsBd)
                    .add(attraction
                            .estimatedChildEntryCost()
                            .multiply(payingChildrenBd));
            activityCost = activityCost.add(attractionTotal);
        }

        BigDecimal totalCost = accommodationCost
                .add(transportCost)
                .add(foodCost)
                .add(activityCost);

        BigDecimal budgetLimit = Objects.requireNonNull(
                state.request().budget(),
                "Trip budget is required."
        );
        boolean withinBudget = totalCost.compareTo(budgetLimit) <= 0;

        return new BudgetResult(
                proposal,
                rooms,
                vehicles,
                accommodationCost,
                transportCost,
                foodCost,
                activityCost,
                totalCost,
                withinBudget
        );
    }

    public ItineraryResult itinerary(
            TripState state,
            String instructions
    ) {
        return required(
                itineraryClient.prompt()
                        .user(userSpec -> configureUserPrompt(
                                userSpec,
                                agentProperties.itinerary(),
                                state,
                                instructions
                        ))
                        .call()
                        .entity(ItineraryResult.class)
        );
    }

    public ReviewResult review(
            TripState state,
            String instructions
    ) {
        ReviewResult result = required(
                reviewClient.prompt()
                        .user(userSpec -> configureUserPrompt(
                                userSpec,
                                agentProperties.review(),
                                state,
                                instructions
                        ))
                        .call()
                        .entity(ReviewResult.class)
        );

        if (result.issues() == null
                || result.recommendations() == null
                || result.summary() == null
                || result.summary().isBlank()) {
            throw new IllegalArgumentException(
                    "Review result is incomplete."
            );
        }

        if (result.valid() && !result.issues().isEmpty()) {
            throw new IllegalArgumentException(
                    "An approved review cannot contain unresolved issues."
            );
        }

        return result;
    }

    public long researchCacheHits() {
        return cacheHits.get();
    }

    public long researchCacheMisses() {
        return cacheMisses.get();
    }

    public long researchCoalescedHits() {
        return coalescedHits.get();
    }

    public int researchCacheSize() {
        synchronized (cacheLock) {
            return researchCache.size();
        }
    }

    private AccommodationOption findAccommodation(List<AccommodationOption> options, String id) {
        for (AccommodationOption option : options) {
            if (option.id().equals(id)) {
                return option;
            }
        }
        throw new IllegalArgumentException(
                "Unknown accommodation ID: " + TripChecks.sanitizeForLog(id)
        );
    }

    private TransportOption findTransport(List<TransportOption> options, String id) {
        for (TransportOption option : options) {
            if (option.id().equals(id)) {
                return option;
            }
        }
        throw new IllegalArgumentException(
                "Unknown transport ID: " + TripChecks.sanitizeForLog(id)
        );
    }

    private void configureUserPrompt(
            ChatClient.PromptUserSpec userSpec,
            AgentProperties.AgentSpec agentSpec,
            TripState state,
            String instructions
    ) {
        String promptTemplate = agentSpec.userPromptText();
        String compactState = SupervisorAgent.capStateForPrompt(
                TripChecks.compactState(state),
                SupervisorAgent.MAX_STATE_PROMPT_CHARS
        );
        userSpec.text(promptTemplate)
                .param("partySummary", TripChecks.partySummary(state.request()))
                .param("state", compactState)
                .param("itineraryIssues", TripChecks.itineraryIssues(state))
                .param("instructions", TripChecks.sanitizeForPrompt(instructions, 1000));
    }

    private static boolean isInitialResearch(TripState state) {
        return state != null
                && state.research() == null
                && state.budget() == null
                && state.itinerary() == null
                && state.review() == null;
    }

    private ResearchResult getCachedResearch(String key) {
        long now = nanoClock.getAsLong();
        synchronized (cacheLock) {
            CacheEntry entry = researchCache.get(key);
            if (entry == null) {
                return null;
            }
            if (now - entry.expiresAtNanos >= 0L) {
                researchCache.remove(key);
                return null;
            }
            return entry.result;
        }
    }

    private void putCachedResearch(String key, ResearchResult result) {
        long expiresAt = nanoClock.getAsLong() + researchCacheTtlNanos;
        synchronized (cacheLock) {
            researchCache.put(key, new CacheEntry(result, expiresAt));
            while (researchCache.size() > researchCacheMaxEntries) {
                var iterator = researchCache.entrySet().iterator();
                if (!iterator.hasNext()) {
                    break;
                }
                iterator.next();
                iterator.remove();
            }
        }
    }

    private static ResearchResult immutableResearchCopy(ResearchResult source) {
        return new ResearchResult(
                List.copyOf(source.accommodationOptions()),
                List.copyOf(source.transportOptions()),
                List.copyOf(source.attractions()),
                source.estimatedFoodCostPerDay(),
                source.estimatedChildFoodCostPerDay(),
                List.copyOf(source.assumptions())
        );
    }

    static String buildResearchCacheKey(TripRequest request, String instructions) {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable.", ex);
        }

        appendField(digest, normalizeText(request.destination()));
        appendField(digest, Integer.toString(request.numberOfDays()));
        appendField(digest, request.budget() == null ? "" : request.budget().stripTrailingZeros().toPlainString());
        appendField(digest, normalizeText(request.preferences()));
        appendField(digest, Integer.toString(request.effectiveAdults()));
        appendField(digest, Integer.toString(TripChecks.calculateRooms(request)));

        List<ChildInfo> children = request.effectiveChildren();
        appendField(digest, Integer.toString(children.size()));
        if (!children.isEmpty()) {
            List<ChildInfo> sorted = children.stream()
                    .sorted(Comparator.comparing(ChildInfo::age, Comparator.nullsLast(Integer::compareTo))
                            .thenComparing(ChildInfo::separateAccommodation))
                    .toList();
            for (ChildInfo child : sorted) {
                appendField(digest, (child.age() == null ? "" : child.age().toString())
                        + ":" + child.separateAccommodation());
            }
        }

        appendField(digest, normalizeText(instructions));
        return HEX.formatHex(digest.digest());
    }

    private static void appendField(MessageDigest digest, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        byte[] lenPrefix = (bytes.length + ":").getBytes(StandardCharsets.UTF_8);
        digest.update(lenPrefix);
        digest.update(bytes);
    }

    private static String normalizeText(String value) {
        if (value == null || value.isBlank()) {
            return "";
        }
        return WHITESPACE.matcher(value.trim()).replaceAll(" ").toLowerCase(Locale.ROOT);
    }

    private <T> T required(T result) {
        return Objects.requireNonNull(
                result,
                "Agent returned no structured result."
        );
    }

    private record CacheEntry(ResearchResult result, long expiresAtNanos) {
    }
}
