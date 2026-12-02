package io.eaglercraft.craftwatch;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.logging.Level;

public final class CraftwatchPlayerControlPlugin extends JavaPlugin {
	private static final int MAX_REQUEST_BYTES = 8192;
	private static final Gson GSON = new Gson();
	private HttpServer httpServer;
	private ExecutorService httpExecutor;
	private byte[] token;

	@Override
	public void onEnable() {
		try {
			token = loadOrCreateToken();
			int port = Integer.parseInt(System.getenv().getOrDefault("DASHBOARD_PLAYER_API_PORT", "4174"));
			if (port < 1 || port > 65535) {
				throw new IllegalArgumentException("DASHBOARD_PLAYER_API_PORT must be between 1 and 65535");
			}
			httpServer = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 16);
			httpExecutor = Executors.newFixedThreadPool(2);
			httpServer.setExecutor(httpExecutor);
			httpServer.createContext("/v1/players", this::handlePlayerRequest);
			httpServer.start();
			getLogger().info("Local player API listening on 127.0.0.1:" + port);
		} catch (Exception exception) {
			getLogger().log(Level.SEVERE, "Could not start the local player API", exception);
			Bukkit.getPluginManager().disablePlugin(this);
		}
	}

	@Override
	public void onDisable() {
		if (httpServer != null) {
			httpServer.stop(0);
		}
		if (httpExecutor != null) {
			httpExecutor.shutdownNow();
		}
	}

	private byte[] loadOrCreateToken() throws IOException {
		Path directory = getDataFolder().toPath();
		Files.createDirectories(directory);
		Path tokenFile = directory.resolve("dashboard-token");
		if (!Files.exists(tokenFile)) {
			byte[] generated = new byte[32];
			new SecureRandom().nextBytes(generated);
			String value = Base64.getUrlEncoder().withoutPadding().encodeToString(generated);
			Files.writeString(tokenFile, value, StandardCharsets.US_ASCII);
			try {
				Files.setPosixFilePermissions(tokenFile, EnumSet.of(
						PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
			} catch (UnsupportedOperationException ignored) {
				getLogger().warning("Could not restrict dashboard-token file permissions on this platform");
			}
		}
		String value = Files.readString(tokenFile, StandardCharsets.US_ASCII).trim();
		if (!value.matches("[A-Za-z0-9_-]{40,64}")) {
			throw new IOException("dashboard-token file is invalid");
		}
		return value.getBytes(StandardCharsets.US_ASCII);
	}

	private void handlePlayerRequest(HttpExchange exchange) throws IOException {
		try {
			exchange.getResponseHeaders().set("Cache-Control", "no-store");
			exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
			if (!authorized(exchange)) {
				sendJson(exchange, 401, Map.of("error", "Unauthorized"));
				return;
			}

			String path = exchange.getRequestURI().getPath();
			if (path.equals("/v1/players") || path.equals("/v1/players/")) {
				if (!exchange.getRequestMethod().equals("GET")) {
					sendJson(exchange, 405, Map.of("error", "Only GET requests are supported"));
					return;
				}
				List<String> players = onServerThread(() ->
						Bukkit.getOnlinePlayers().stream().map(Player::getName).sorted().toList());
				sendJson(exchange, 200, Map.of("players", players));
				return;
			}
			if (!path.startsWith("/v1/players/")) {
				sendJson(exchange, 404, Map.of("error", "Not found"));
				return;
			}
			String suffix = path.substring("/v1/players/".length());
			String[] segments = suffix.split("/", -1);
			if (segments.length < 1 || segments.length > 2 || !segments[0].matches("[A-Za-z0-9_]{1,16}")) {
				sendJson(exchange, 400, Map.of("error", "Invalid player name"));
				return;
			}

			String playerName = segments[0];
			if (segments.length == 1 && exchange.getRequestMethod().equals("GET")) {
				JsonObject player = onServerThread(() -> toJson(requireOnlinePlayer(playerName)));
				sendJson(exchange, 200, player);
				return;
			}
			if (segments.length == 2 && segments[1].equals("stats")
					&& exchange.getRequestMethod().equals("PATCH")) {
				JsonObject body = readJsonBody(exchange);
				JsonObject player = onServerThread(() -> {
					Player target = requireOnlinePlayer(playerName);
					applyStats(target, body);
					return toJson(target);
				});
				sendJson(exchange, 200, player);
				return;
			}
			if (segments.length == 2 && segments[1].equals("items")
					&& exchange.getRequestMethod().equals("PUT")) {
				JsonObject body = readJsonBody(exchange);
				JsonObject player = onServerThread(() -> {
					Player target = requireOnlinePlayer(playerName);
					applyItem(target, body);
					return toJson(target);
				});
				sendJson(exchange, 200, player);
				return;
			}
			sendJson(exchange, 405, Map.of("error", "Unsupported player API method"));
		} catch (ApiException exception) {
			sendJson(exchange, exception.status, Map.of("error", exception.getMessage()));
		} catch (TimeoutException exception) {
			sendJson(exchange, 503, Map.of("error", "Minecraft did not respond in time"));
		} catch (ExecutionException exception) {
			Throwable cause = exception.getCause();
			if (cause instanceof ApiException apiException) {
				sendJson(exchange, apiException.status, Map.of("error", apiException.getMessage()));
			} else {
				getLogger().log(Level.SEVERE, "Player API operation failed", cause);
				sendJson(exchange, 500, Map.of("error", "Player API operation failed"));
			}
		} catch (Exception exception) {
			getLogger().log(Level.SEVERE, "Player API request failed", exception);
			sendJson(exchange, 500, Map.of("error", "Player API request failed"));
		} finally {
			exchange.close();
		}
	}

	private boolean authorized(HttpExchange exchange) {
		String authorization = exchange.getRequestHeaders().getFirst("Authorization");
		if (authorization == null || !authorization.startsWith("Bearer ")) {
			return false;
		}
		return MessageDigest.isEqual(token, authorization.substring(7).getBytes(StandardCharsets.US_ASCII));
	}

	private JsonObject readJsonBody(HttpExchange exchange) throws IOException {
		String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
		if (contentType == null || !contentType.toLowerCase().startsWith("application/json")) {
			throw new ApiException(415, "Request must use JSON");
		}
		byte[] body = exchange.getRequestBody().readNBytes(MAX_REQUEST_BYTES + 1);
		if (body.length > MAX_REQUEST_BYTES) {
			throw new ApiException(413, "Request body is too large");
		}
		JsonElement parsed;
		try {
			parsed = JsonParser.parseString(new String(body, StandardCharsets.UTF_8));
		} catch (JsonParseException exception) {
			throw new ApiException(400, "Request body must be valid JSON");
		}
		if (!parsed.isJsonObject()) {
			throw new ApiException(400, "Request body must be a JSON object");
		}
		return parsed.getAsJsonObject();
	}

	private JsonObject toJson(Player player) {
		JsonObject result = new JsonObject();
		result.addProperty("name", player.getName());
		result.addProperty("uuid", player.getUniqueId().toString());
		result.addProperty("health", player.getHealth());
		result.addProperty("maxHealth", player.getMaxHealth());
		result.addProperty("foodLevel", player.getFoodLevel());
		result.addProperty("saturation", player.getSaturation());
		result.add("inventory", itemsToJson(player.getInventory()));
		result.add("enderChest", itemsToJson(player.getEnderChest()));
		return result;
	}

	private com.google.gson.JsonArray itemsToJson(Inventory inventory) {
		com.google.gson.JsonArray items = new com.google.gson.JsonArray();
		for (int slot = 0; slot < inventory.getSize(); slot++) {
			ItemStack item = inventory.getItem(slot);
			JsonObject entry = new JsonObject();
			entry.addProperty("slot", slot);
			entry.addProperty("material", item == null || item.isEmpty()
					? "minecraft:air"
					: item.getType().getKey().toString());
			entry.addProperty("amount", item == null || item.isEmpty() ? 0 : item.getAmount());
			items.add(entry);
		}
		return items;
	}

	private void applyStats(Player player, JsonObject body) {
		if (!body.keySet().stream().allMatch(Set.of("health", "foodLevel", "saturation")::contains)) {
			throw new ApiException(400, "Only health, foodLevel, and saturation can be updated");
		}
		if (body.size() == 0) {
			throw new ApiException(400, "At least one player stat is required");
		}
		if (body.has("foodLevel")) {
			player.setFoodLevel(integer(body, "foodLevel", 0, 20));
		}
		if (body.has("saturation")) {
			player.setSaturation((float) number(body, "saturation", 0, 20));
		}
		if (body.has("health")) {
			player.setHealth(number(body, "health", 0, player.getMaxHealth()));
		}
	}

	private void applyItem(Player player, JsonObject body) {
		if (!body.keySet().stream().allMatch(Set.of("container", "slot", "material", "amount")::contains)) {
			throw new ApiException(400, "Only container, slot, material, and amount can be updated");
		}
		if (!body.has("container") || !body.get("container").isJsonPrimitive()
				|| !body.getAsJsonPrimitive("container").isString()) {
			throw new ApiException(400, "Container must be inventory or enderChest");
		}
		String containerName = body.get("container").getAsString();
		Inventory container = switch (containerName) {
			case "inventory" -> player.getInventory();
			case "enderChest" -> player.getEnderChest();
			default -> throw new ApiException(400, "Container must be inventory or enderChest");
		};
		int slot = integer(body, "slot", 0, container.getSize() - 1);
		int amount = integer(body, "amount", 0, 64);
		if (amount == 0) {
			container.clear(slot);
			return;
		}
		if (!body.has("material") || !body.get("material").isJsonPrimitive()
				|| !body.getAsJsonPrimitive("material").isString()) {
			throw new ApiException(400, "A material name is required");
		}
		Material material = Material.matchMaterial(body.get("material").getAsString());
		if (material == null || !material.isItem() || material.isAir()) {
			throw new ApiException(400, "Unknown or non-item material");
		}
		if (amount > material.getMaxStackSize()) {
			throw new ApiException(400, "Amount exceeds this item's stack size");
		}

		ItemStack existing = container.getItem(slot);
		if (existing != null && !existing.isEmpty() && existing.getType() == material) {
			existing.setAmount(amount);
		} else {
			container.setItem(slot, new ItemStack(material, amount));
		}
	}

	private double number(JsonObject body, String key, double minimum, double maximum) {
		JsonElement value = body.get(key);
		if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
			throw new ApiException(400, key + " must be a number");
		}
		double number = value.getAsDouble();
		if (!Double.isFinite(number) || number < minimum || number > maximum) {
			throw new ApiException(400, key + " must be between " + minimum + " and " + maximum);
		}
		return number;
	}

	private int integer(JsonObject body, String key, int minimum, int maximum) {
		double number = number(body, key, minimum, maximum);
		if (number != Math.rint(number)) {
			throw new ApiException(400, key + " must be a whole number");
		}
		return (int) number;
	}

	private Player requireOnlinePlayer(String name) {
		Player player = Bukkit.getPlayerExact(name);
		if (player == null) {
			throw new ApiException(404, "Player is not online");
		}
		return player;
	}

	private <T> T onServerThread(Callable<T> action) throws InterruptedException, ExecutionException, TimeoutException {
		Future<T> future = Bukkit.getScheduler().callSyncMethod(this, action);
		return future.get(5, TimeUnit.SECONDS);
	}

	private void sendJson(HttpExchange exchange, int status, Object body) throws IOException {
		byte[] response = GSON.toJson(body).getBytes(StandardCharsets.UTF_8);
		exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
		exchange.sendResponseHeaders(status, response.length);
		exchange.getResponseBody().write(response);
		exchange.getResponseBody().close();
	}

	private static final class ApiException extends RuntimeException {
		private final int status;

		private ApiException(int status, String message) {
			super(message);
			this.status = status;
		}
	}
}
