"""The car: Tata Tiago EV, 2024 (the owner's car). Millimetres.

Published figures (CarDekho, ZigWheels, Team-BHP spec pages, read 15 Dec 2026). Autocar India's
2026 page lists a later revision as 3825 x 1684 x 1562; the 2024 car is the first set.
Track widths are not published on those pages.
"""
LENGTH = 3769
WIDTH = 1677            # body, without the mirrors
HEIGHT = 1536
WHEELBASE = 2400
GROUND_CLEARANCE = 165
TYRE = '175/65 R14'
TYRE_DIAMETER = 14 * 25.4 + 2 * 175 * 0.65      # 583

# Where the cameras sit on the car, measured by the owner with a tape (15 Dec 2026).
# x forward from the car's centre, y up from the ground, z right of the centre line; None = not measured yet.
FRONT_BUMPER_BEYOND_CAMERA = 8   # the front bumper reaches "just less than 1 cm" further than the camera
REAR_BUMPER_BEYOND_CAMERA = 35   # the rear bumper reaches "around 3.5 cm" further than the camera
REAR_BUMPER_BELOW_CAMERA = 108   # its top edge is "around 108 mm" below the rear camera's lens (tape, 15 Dec 2026)
MIRROR_CAMERA_FROM_TIP = 70     # each mirror camera is 70 mm in from the tip of its mirror
MIRROR_TIP_TO_TIP = 1933        # across both mirrors, unfolded
MIRROR_CAMERA_FROM_FRONT = 1330 # along the car from the tip of the front bumper, "around 1.33 m"

CAMERA_POSITIONS = {
    'front': {'x': LENGTH / 2 - FRONT_BUMPER_BEYOND_CAMERA, 'y': 629, 'z': -97},     # 97 mm left of centre
    'rear':  {'x': -LENGTH / 2 + REAR_BUMPER_BEYOND_CAMERA, 'y': 777, 'z': 0},       # exactly on the centre line
    'left':  {'x': LENGTH / 2 - MIRROR_CAMERA_FROM_FRONT, 'y': 953, 'z': -(MIRROR_TIP_TO_TIP / 2 - MIRROR_CAMERA_FROM_TIP)}, 
    'right': {'x': LENGTH / 2 - MIRROR_CAMERA_FROM_FRONT, 'y': 953, 'z': MIRROR_TIP_TO_TIP / 2 - MIRROR_CAMERA_FROM_TIP}, 
}
