package com.backend.timeslot;

import java.time.LocalTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import com.backend.common.exception.DuplicateResourceException;
import com.backend.common.exception.InvalidRequestException;
import com.backend.common.exception.ResourceNotFoundException;

@Service
public class TimeSlotService {

    private static final Set<String> ALLOWED_DAYS = Set.of(
            "MONDAY", "TUESDAY", "WEDNESDAY", "THURSDAY", "FRIDAY");

    private static final Map<LocalTime, LocalTime> ALLOWED_PERIODS = Map.of(
            LocalTime.of(10, 30), LocalTime.of(11, 30),
            LocalTime.of(11, 30), LocalTime.of(12, 30),
            LocalTime.of(12, 30), LocalTime.of(13, 30),
            LocalTime.of(14, 30), LocalTime.of(15, 30),
            LocalTime.of(15, 30), LocalTime.of(16, 30),
            LocalTime.of(16, 30), LocalTime.of(17, 30));

    @Autowired
    private TimeSlotRepository timeSlotRepository;

    public List<TimeSlotResponseModel> getAllTimeSlots() {
        return timeSlotRepository.findAll().stream().map(this::toResponse).toList();
    }

    public TimeSlotResponseModel getTimeSlotById(Long id) {
        TimeSlotEntity entity = timeSlotRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Time slot not found with id: " + id));
        return toResponse(entity);
    }

    public TimeSlotResponseModel createTimeSlot(TimeSlotRequestModel request) {
        String normalizedDay = normalizeDay(request.getDay());
        validateTimeRange(request.getStartTime(), request.getEndTime());
        validateUnique(normalizedDay, request.getStartTime(), request.getEndTime(), null);
        validateNoOverlap(normalizedDay, request.getStartTime(), request.getEndTime(), null);

        TimeSlotEntity entity = new TimeSlotEntity();
        entity.setDay(normalizedDay);
        entity.setStartTime(request.getStartTime());
        entity.setEndTime(request.getEndTime());

        try {
            TimeSlotEntity saved = timeSlotRepository.save(entity);
            return toResponse(saved);
        } catch (DataIntegrityViolationException ex) {
            throw new DuplicateResourceException("Time slot already exists for the same day and time range");
        }
    }

    public TimeSlotResponseModel updateTimeSlot(Long id, TimeSlotRequestModel request) {
        TimeSlotEntity existing = timeSlotRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Time slot not found with id: " + id));

        String normalizedDay = normalizeDay(request.getDay());
        validateTimeRange(request.getStartTime(), request.getEndTime());
        validateUnique(normalizedDay, request.getStartTime(), request.getEndTime(), id);
        validateNoOverlap(normalizedDay, request.getStartTime(), request.getEndTime(), id);

        existing.setDay(normalizedDay);
        existing.setStartTime(request.getStartTime());
        existing.setEndTime(request.getEndTime());

        try {
            TimeSlotEntity saved = timeSlotRepository.save(existing);
            return toResponse(saved);
        } catch (DataIntegrityViolationException ex) {
            throw new DuplicateResourceException("Time slot already exists for the same day and time range");
        }
    }

    public void deleteTimeSlot(Long id) {
        if (!timeSlotRepository.existsById(id)) {
            throw new ResourceNotFoundException("Time slot not found with id: " + id);
        }
        timeSlotRepository.deleteById(id);
    }

    private void validateTimeRange(LocalTime startTime, LocalTime endTime) {
        if (startTime == null || endTime == null) {
            return;
        }
        LocalTime expectedEnd = ALLOWED_PERIODS.get(startTime);
        if (expectedEnd == null || !expectedEnd.equals(endTime)) {
            throw new InvalidRequestException(
                    "Time slot must match one of the institution's one-hour periods; "
                            + "valid periods are 10:30-11:30, 11:30-12:30, 12:30-13:30, "
                            + "14:30-15:30, 15:30-16:30, and 16:30-17:30");
        }
    }

    private void validateNoOverlap(String day, LocalTime startTime, LocalTime endTime, Long currentId) {
        for (TimeSlotEntity slot : timeSlotRepository.findAll()) {
            if (currentId != null && currentId.equals(slot.getId())) {
                continue;
            }
            if (day.equalsIgnoreCase(slot.getDay())
                    && startTime.isBefore(slot.getEndTime())
                    && slot.getStartTime().isBefore(endTime)) {
                throw new InvalidRequestException(
                        "Time slot overlaps an existing slot on " + day);
            }
        }
    }

    private void validateUnique(String day, LocalTime startTime, LocalTime endTime, Long currentId) {
        timeSlotRepository.findByDayIgnoreCaseAndStartTimeAndEndTime(day, startTime, endTime).ifPresent(found -> {
            if (currentId == null || !found.getId().equals(currentId)) {
                throw new DuplicateResourceException("Time slot already exists for the same day and time range");
            }
        });
    }

    private String normalizeDay(String day) {
        if (day == null) {
            return null;
        }

        String normalized = day.trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_DAYS.contains(normalized)) {
            throw new InvalidRequestException("Day must be a valid weekday");
        }
        return normalized;
    }

    private TimeSlotResponseModel toResponse(TimeSlotEntity entity) {
        return new TimeSlotResponseModel(
                entity.getId(),
                entity.getDay(),
                entity.getStartTime(),
                entity.getEndTime());
    }
}
