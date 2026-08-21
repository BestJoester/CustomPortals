package com.joey.customportals;

import org.bukkit.Axis;
import org.bukkit.Location;
import org.bukkit.Material;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public class PortalInstance {
    private final String id;
    private final Location corner1;
    private final Location corner2;
    private String worldName;
    private String destinationWorld;
    private String destinationServer;
    private final Material frameMaterial;
    private final double scale;
    private final Axis axis;
    private final UUID creatorUUID;
    private final long createdTimestamp;
    private boolean linked;
    private final List<Location> interiorBlocks;

    public PortalInstance(String id, Location corner1, Location corner2, String worldName,
                          String destinationWorld, String destinationServer, Material frameMaterial, double scale,
                          Axis axis, UUID creatorUUID, long createdTimestamp, boolean linked,
                          List<Location> interiorBlocks) {
        this.id = id;
        this.corner1 = corner1;
        this.corner2 = corner2;
        this.worldName = worldName;
        this.destinationWorld = destinationWorld;
        this.destinationServer = destinationServer;
        this.frameMaterial = frameMaterial;
        this.scale = scale;
        this.axis = axis;
        this.creatorUUID = creatorUUID;
        this.createdTimestamp = createdTimestamp;
        this.linked = linked;
        this.interiorBlocks = new ArrayList<>(interiorBlocks);
    }

    public boolean containsLocation(Location loc) {
        if (loc.getWorld() == null || !loc.getWorld().getName().equals(worldName)) {
            return false;
        }
        for (Location interior : interiorBlocks) {
            if (interior.getBlockX() == loc.getBlockX()
                    && interior.getBlockY() == loc.getBlockY()
                    && interior.getBlockZ() == loc.getBlockZ()) {
                return true;
            }
        }
        return false;
    }

    public String getId() { return id; }
    public Location getCorner1() { return corner1; }
    public Location getCorner2() { return corner2; }
    public String getWorldName() { return worldName; }
    public void setWorldName(String worldName) { this.worldName = worldName; }
    public String getDestinationWorld() { return destinationWorld; }
    public void setDestinationWorld(String destinationWorld) { this.destinationWorld = destinationWorld; }
    public String getDestinationServer() { return destinationServer; }
    public void setDestinationServer(String destinationServer) { this.destinationServer = destinationServer; }
    public Material getFrameMaterial() { return frameMaterial; }
    public double getScale() { return scale; }
    public Axis getAxis() { return axis; }
    public UUID getCreatorUUID() { return creatorUUID; }
    public long getCreatedTimestamp() { return createdTimestamp; }
    public boolean isLinked() { return linked; }
    public void setLinked(boolean linked) { this.linked = linked; }
    public List<Location> getInteriorBlocks() { return interiorBlocks; }
}
