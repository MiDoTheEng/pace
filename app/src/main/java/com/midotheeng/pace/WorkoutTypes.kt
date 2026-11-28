package com.midotheeng.pace

/** CMF workout codes (from Gadgetbridge's CmfActivityType) and their Strava sport types. */
object WorkoutTypes {
    private val names = mapOf(
        3 to "Indoor Running",
        2 to "Outdoor Running",
        1 to "Outdoor Walking",
        25 to "Indoor Walking",
        5 to "Outdoor Cycling",
        114 to "Indoor Cycling",
        4 to "Mountain Hike",
        26 to "Hiking",
        24 to "Cross Trainer",
        16 to "Free Training",
        19 to "Strength Training",
        15 to "Yoga",
        33 to "Boxing",
        14 to "Rower",
        13 to "Dynamic Cycle",
        115 to "Stair Stepper",
        38 to "Treadmill",
        53 to "Kickboxing",
        92 to "HIIT",
        78 to "Fitness Exercises",
        6 to "Jump Roping",
        44 to "Pilates",
        116 to "Crossfit",
        46 to "Functional Training",
        47 to "Physical Training",
        37 to "Taekwondo",
        80 to "Tae Bo",
        27 to "Cross Country Running",
        41 to "Karate",
        84 to "Fencing",
        75 to "Core Training",
        117 to "Kendo",
        86 to "Horizontal Bar",
        87 to "Parallel Bar",
        146 to "Cooldown",
        43 to "Cross Training",
        17 to "Sit Ups",
        77 to "Fitness Gaming",
        148 to "Aerobic Exercise",
        149 to "Rolling",
        49 to "Flexibility",
        35 to "Gymnastics",
        39 to "Track And Field",
        103 to "Push Ups",
        153 to "Battle Rope",
        154 to "Smith Machine",
        102 to "Pull Ups",
        104 to "Plank",
        158 to "Javelin",
        108 to "Long Jump",
        106 to "High Jump",
        95 to "Trampoline",
        159 to "Dumbbell",
        118 to "Belly Dance",
        119 to "Jazz Dance",
        51 to "Latin Dance",
        54 to "Ballet",
        52 to "Street Dance",
        155 to "Zumba",
        120 to "Other Dance",
        88 to "Roller Skating",
        56 to "Martial Arts",
        31 to "Tai Chi",
        89 to "Hula Hooping",
        67 to "Disc Sports",
        90 to "Darts",
        48 to "Archery",
        29 to "Horse Riding",
        112 to "Kite Flying",
        113 to "Swing",
        21 to "Stairs",
        66 to "Fishing",
        150 to "Hand Cycling",
        151 to "Mind And Body",
        83 to "Wrestling",
        156 to "Kabaddi",
        160 to "Karting",
        9 to "Badminton",
        10 to "Table Tennis",
        12 to "Tennis",
        124 to "Billiards",
        59 to "Bowling",
        73 to "Volleyball",
        32 to "Shuttlecock",
        57 to "Handball",
        58 to "Baseball",
        85 to "Softball",
        11 to "Cricket",
        68 to "Rugby",
        30 to "Hockey",
        60 to "Squash",
        129 to "Dodgeball",
        7 to "Soccer",
        8 to "Basketball",
        55 to "Australian Football",
        69 to "Golf",
        91 to "Pickleball",
        152 to "Lacross",
        157 to "Shot",
        125 to "Beach Soccer",
        126 to "Beach Volleyball",
        127 to "Gateball",
        128 to "Sepak Takraw",
        130 to "Sailing",
        100 to "Surfing",
        135 to "Jet Skiing",
        76 to "Skating",
        36 to "Ice Hockey",
        61 to "Curling",
        62 to "Snowboarding",
        110 to "Cross Country Skiing",
        72 to "Snow Sports",
        34 to "Skiing",
        138 to "Luge",
        96 to "Skateboarding",
        105 to "Rock Climbing",
        147 to "Hunting",
        142 to "Parachuting",
        143 to "Auto Racing",
        98 to "Parkour",
    )

    fun name(code: Int) = names[code] ?: "Workout"

    /** Strava sport_type, plus whether it was indoors ("trainer"). */
    fun strava(code: Int): Pair<String, Boolean> = when (code) {
        0x02 -> "Run" to false
        0x03, 0x26 -> "Run" to true
        0x1B -> "TrailRun" to false
        0x01 -> "Walk" to false
        0x19 -> "Walk" to true
        0x05 -> "Ride" to false
        0x72, 0x0D -> "Ride" to true
        0x04, 0x1A -> "Hike" to false
        0x18 -> "Elliptical" to true
        0x13, 0x9F, 0x9A -> "WeightTraining" to true
        0x0F -> "Yoga" to true
        0x0E -> "Rowing" to true
        0x73, 0x15 -> "StairStepper" to true
        0x5C -> "HighIntensityIntervalTraining" to true
        0x2C -> "Pilates" to true
        0x74 -> "Crossfit" to true
        0x09 -> "Badminton" to false
        0x0A -> "TableTennis" to false
        0x0C -> "Tennis" to false
        0x07 -> "Soccer" to false
        0x45 -> "Golf" to false
        0x3C -> "Squash" to false
        0x5B -> "Pickleball" to false
        0x64 -> "Surfing" to false
        0x82 -> "Sail" to false
        0x58 -> "InlineSkate" to false
        0x4C -> "IceSkate" to false
        else -> "Workout" to true
    }

    /** TCX only knows Running / Biking / Other. */
    fun tcxSport(code: Int) = when (strava(code).first) {
        "Run", "TrailRun" -> "Running"
        "Ride" -> "Biking"
        else -> "Other"
    }
}
