package com.joey.customportals;

import org.bukkit.Material;

public record PortalDefinition(
    Material frameMaterial,
    String worldName,
    double scale,
    String gamemode,
    String server
) {}
